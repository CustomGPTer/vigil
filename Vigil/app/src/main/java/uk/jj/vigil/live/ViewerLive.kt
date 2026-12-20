// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import uk.jj.vigil.core.LinkJson
import uk.jj.vigil.core.LinkLabels
import uk.jj.vigil.core.LiveMessage
import uk.jj.vigil.core.SignalOffer
import uk.jj.vigil.drive.DriveAccount
import uk.jj.vigil.drive.NotSignedInException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID

enum class LiveStage {
    CONNECTING,
    /** Direct, moving picture. */
    LIVE,
    /** A direct link could not be made; a fresh still arrives every few seconds instead. */
    SNAPSHOTS,
    /** The camera has not been heard from recently. */
    OFFLINE,
    SIGNED_OUT,
}

data class ViewerLiveState(
    val stage: LiveStage = LiveStage.CONNECTING,
    val still: Bitmap? = null,
    val micAvailable: Boolean = false,
    val talking: Boolean = false,
    val callOpen: Boolean = false,
    val muted: Boolean = false,
    val torchOn: Boolean = false,
    val sirenOn: Boolean = false,
    /** What the arm switch should show; null until the camera has been heard from. */
    val armed: Boolean? = null,
    /** A short line shown for a few seconds after a button is pressed ("Siren sent"). */
    val note: String? = null,
)

/**
 * The viewer's end of live view for one camera.
 *
 * It first tries for a direct link. If the camera does not answer, or the two networks will not let
 * the phones reach each other, it falls back to showing a fresh still picture every few seconds
 * through Drive, and keeps trying for a direct link in the background.
 */
class ViewerLive(
    private val context: Context,
    private val account: DriveAccount,
    private val repo: ViewerRepo,
    private val cameraId: String,
    /** "Same Wi-Fi only": never set up live video across the internet; away from home, stills only. */
    private val wifiOnly: Boolean = false,
    /** This phone's id, sent with every instruction so the camera can check this phone's role. */
    private val sender: String? = null,
    /** False on a view-only phone: the microphone is never offered to the camera. */
    private val canTalk: Boolean = true,
) {
    private val factory = Rtc.factory(context)
    private val speaker = SpeakerRoute(context)
    private val lan = LanClient(context)
    private val mutable = MutableStateFlow(ViewerLiveState())
    val state: StateFlow<ViewerLiveState> = mutable.asStateFlow()

    private val videoTrack = MutableStateFlow<VideoTrack?>(null)
    /** The camera's moving picture, once the direct link is up. */
    val video: StateFlow<VideoTrack?> = videoTrack.asStateFlow()

    private var job: Job? = null
    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private var micSource: AudioSource? = null
    private var micTrack: AudioTrack? = null
    private var remoteAudio: AudioTrack? = null
    private var requestFileId: String? = null
    @Volatile private var armedSetAtMs = 0L
    private var sirenTimer: Job? = null

    fun start(scope: CoroutineScope) {
        if (job != null) return
        job = scope.launch(Dispatchers.Default) {
            try {
                session()
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotSignedInException) {
                mutable.update { it.copy(stage = LiveStage.SIGNED_OUT) }
            } catch (e: Exception) {
                Log.w(TAG, "Live session ended", e)
                mutable.update { it.copy(stage = LiveStage.OFFLINE) }
            } finally {
                // The link is only ever closed here, by the session that owns it, once that session
                // has stopped using it.
                withContext(NonCancellable) { closePeer() }
            }
        }
    }

    /** Ends the session. The link is closed as the session winds down. Safe to call more than once. */
    fun stop(scope: CoroutineScope) {
        job?.cancel()
        job = null
        val pending = requestFileId
        requestFileId = null
        if (pending != null) scope.launch { runCatching { account.call { it.delete(pending) } } }
    }

    // ----------------------------------------------------------------------------- controls

    /** Hold-to-talk: the microphone is live only while [on] is true (unless an open call is running). */
    fun setTalking(on: Boolean) {
        mutable.update { it.copy(talking = on) }
        applyMic()
    }

    /** Open two-way call: the microphone stays live until switched off. */
    fun setCallOpen(on: Boolean) {
        mutable.update { it.copy(callOpen = on) }
        applyMic()
    }

    fun setMuted(muted: Boolean) {
        mutable.update { it.copy(muted = muted) }
        runCatching { remoteAudio?.setEnabled(!muted) }
    }

    fun say(text: String) = send(LiveMessage(LiveMessage.SAY, text = text))

    fun setTorch(on: Boolean) {
        if (send(LiveMessage(LiveMessage.TORCH, on = on))) mutable.update { it.copy(torchOn = on) }
    }

    fun switchLens() = send(LiveMessage(LiveMessage.SWITCH_LENS))

    /** Arm or disarm. Works without a direct link too; then it takes a few seconds to arrive. */
    fun setArmed(scope: CoroutineScope, armed: Boolean) {
        mutable.update { it.copy(armed = armed) }
        armedSetAtMs = System.currentTimeMillis()
        deliver(scope, LiveMessage(LiveMessage.ARM, on = armed), if (armed) "Armed" else "Disarmed")
    }

    fun setSiren(scope: CoroutineScope, on: Boolean) {
        mutable.update { it.copy(sirenOn = on) }
        deliver(scope, LiveMessage(LiveMessage.SIREN, on = on), if (on) "Siren on" else "Siren off")
        sirenTimer?.cancel()
        // The camera stops the siren by itself after 30 seconds; show the same here.
        sirenTimer = if (on) scope.launch {
            delay(SIREN_MS)
            mutable.update { it.copy(sirenOn = false) }
        } else null
    }

    fun flash(scope: CoroutineScope) = deliver(scope, LiveMessage(LiveMessage.FLASH), "Torch flashing")

    /** Plays the camera's warning (the user's own recording, or the spoken text). */
    fun warn(scope: CoroutineScope) = deliver(scope, LiveMessage(LiveMessage.WARN), "Warning played")

    fun clearNote() = mutable.update { it.copy(note = null) }

    /** Over the direct link if it is up, otherwise left for the camera in Drive. */
    private fun deliver(scope: CoroutineScope, message: LiveMessage, done: String) {
        if (send(message)) {
            mutable.update { it.copy(note = done) }
            return
        }
        mutable.update { it.copy(note = "Sending…") }
        scope.launch {
            val sent = runCatching { repo.sendCommand(cameraId, message) }.isSuccess
            mutable.update { it.copy(note = if (sent) "$done. The camera will act within a few seconds" else "Could not reach the camera. Check your connection") }
        }
    }

    /** How long to keep showing what the user just chose before believing the camera's older report. */
    fun armedSettleRemainingMs(): Long = (armedSetAtMs + ARMED_SETTLE_MS - System.currentTimeMillis()).coerceAtLeast(0)

    /** The camera's own report of whether it is armed (a timetable or arm-when-away may change it). */
    fun onReportedArmed(reported: Boolean) {
        if (armedSettleRemainingMs() == 0L && mutable.value.armed != reported) mutable.update { it.copy(armed = reported) }
    }

    private fun applyMic() {
        val s = mutable.value
        runCatching { micTrack?.setEnabled(s.talking || s.callOpen) }
    }

    private fun send(message: LiveMessage): Boolean {
        val bytes = LinkJson.encode(message.copy(from = sender)).toByteArray(StandardCharsets.UTF_8)
        // The channel may be closed by the session at any moment; a failed send is simply "not sent".
        return runCatching {
            val open = channel?.takeIf { it.state() == DataChannel.State.OPEN } ?: return false
            open.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------------------ session

    private suspend fun session() {
        // Without a Google sign-in (or with no internet) the same-Wi-Fi shortcut can still work for a
        // camera this phone already knows, so a failed sign-in does not end the session by itself.
        val signedIn = runCatching { account.ensureToken() }.getOrDefault(false)
        if (repo.beacon(cameraId) == null) runCatching { repo.refresh() }

        var attempt = 0
        while (true) {
            val beacon = repo.beacon(cameraId)
            if (beacon == null && !signedIn) {
                mutable.update { it.copy(stage = LiveStage.SIGNED_OUT) }
                return
            }
            val online = signedIn && beacon?.isOnline(System.currentTimeMillis()) == true
            val knowsLanKey = beacon?.lanKey != null

            if (online || knowsLanKey) {
                if (online || attempt == 0) mutable.update { it.copy(stage = LiveStage.CONNECTING) }
                val dropped = connectDirect(useDrive = online && !wifiOnly)
                if (dropped != null) {
                    // Linked. Stay here until the link drops, then go round again.
                    attempt = 0
                    dropped.await()
                    closePeer()
                    continue
                }
                closePeer()
            }
            attempt++

            // No direct link: show stills for a while, then try again.
            mutable.update { it.copy(stage = if (online) LiveStage.SNAPSHOTS else LiveStage.OFFLINE) }
            stillsFor(if (online) RETRY_DIRECT_MS else RETRY_OFFLINE_MS, askCamera = online)
            runCatching { repo.refresh() }
        }
    }

    /**
     * Tries to link directly to the camera.
     *
     * The request goes to the camera over the local network if the camera is on this Wi-Fi (about a
     * second, no internet needed). Otherwise, when [useDrive] is set, it is left for the camera in
     * Drive, which takes a few seconds longer.
     *
     * @return null if no link could be made; otherwise something that completes when the link drops.
     */
    private suspend fun connectDirect(useDrive: Boolean): CompletableDeferred<Unit>? {
        val connected = CompletableDeferred<Unit>()
        val dropped = CompletableDeferred<Unit>()
        val events = object : PeerEvents() {
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> connected.complete(Unit)
                    PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.CLOSED -> dropped.complete(Unit)
                    else -> Unit
                }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                when (val track = transceiver?.receiver?.track()) {
                    is VideoTrack -> videoTrack.value = track
                    is AudioTrack -> {
                        remoteAudio = track
                        track.setEnabled(!mutable.value.muted)
                    }
                    else -> Unit
                }
            }
        }

        val connection = factory.createPeerConnection(Rtc.configuration(), events) ?: return null
        peer = connection
        val session = UUID.randomUUID().toString()
        var offerFileId: String? = null
        try {
            connection.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
            )
            val micAllowed = canTalk &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (micAllowed) {
                val source = factory.createAudioSource(MediaConstraints())
                val track = factory.createAudioTrack("viewer-mic", source)
                // Nothing is sent from this phone's microphone until the user holds Talk or opens a call.
                track.setEnabled(false)
                micSource = source
                micTrack = track
                connection.addTrack(track, listOf("viewer"))
            } else {
                connection.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
                )
            }
            mutable.update { it.copy(micAvailable = micAllowed, talking = false, callOpen = false) }
            channel = connection.createDataChannel("control", DataChannel.Init())

            connection.applyLocal(connection.offer())
            val sdp = connection.completeLocalDescription(events)
            val offer = SignalOffer(session, sdp, System.currentTimeMillis(), wantsTalk = micAllowed)
            val lanKey = repo.beacon(cameraId)?.lanKey
            var answerSdp: String? = if (lanKey != null) lan.exchange(cameraId, lanKey, offer)?.sdp else null

            if (answerSdp == null) {
                if (!useDrive) return null
                offerFileId = account.call {
                    it.createFile(
                        name = "offer-$session.json",
                        mimeType = "application/json",
                        parentId = account.systemFolder(),
                        properties = mapOf(
                            LinkLabels.KIND to LinkLabels.KIND_OFFER,
                            LinkLabels.TO to cameraId,
                            LinkLabels.SESSION to session,
                        ),
                        content = LinkJson.encode(offer).toByteArray(),
                    )
                }
                answerSdp = withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
                    var found: String? = null
                    while (found == null) {
                        delay(1_000)
                        val files = account.call {
                            it.findByProperties(mapOf(LinkLabels.KIND to LinkLabels.KIND_ANSWER, LinkLabels.SESSION to session))
                        }
                        val file = files.firstOrNull() ?: continue
                        found = LinkJson.answer(String(account.call { it.download(file.id) }))?.sdp
                        runCatching { account.call { it.delete(file.id) } }
                    }
                    found
                }
                if (answerSdp == null) {
                    // The camera never picked the request up. Remove it so it is not answered late.
                    offerFileId?.let { id -> runCatching { account.call { it.delete(id) } } }
                    return null
                }
            }

            connection.applyRemote(SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connected.await() } ?: return null

            speaker.enter()
            mutable.update { it.copy(stage = LiveStage.LIVE) }
            keepAlive(dropped)
            return dropped
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSignedInException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Direct link failed", e)
            return null
        }
    }

    /** Tells the camera the viewer is still there, so it can drop the link when the viewer goes. */
    private fun CoroutineScope.keepAliveLoop(dropped: CompletableDeferred<Unit>) = launch {
        var unsent = 0
        while (isActive && !dropped.isCompleted) {
            if (send(LiveMessage(LiveMessage.PING))) unsent = 0 else unsent++
            // The control channel has been shut for a while: treat the link as gone.
            if (unsent > 6) dropped.complete(Unit)
            delay(5_000)
        }
    }

    private suspend fun keepAlive(dropped: CompletableDeferred<Unit>) {
        CoroutineScope(currentCoroutineContext()).keepAliveLoop(dropped)
    }

    /** Shows stills for [durationMs]. When [askCamera] is set the camera is asked to send them quickly. */
    private suspend fun stillsFor(durationMs: Long, askCamera: Boolean) {
        val end = System.currentTimeMillis() + durationMs
        var askedAtMs = 0L
        while (System.currentTimeMillis() < end) {
            val now = System.currentTimeMillis()
            if (askCamera && now - askedAtMs > REQUEST_RENEW_MS) {
                askedAtMs = now
                runCatching { askForStills() }
            }
            val fileId = repo.beacon(cameraId)?.snapshotFileId
            if (fileId != null) {
                runCatching { repo.loadStill(fileId) }.getOrNull()?.let { picture -> mutable.update { it.copy(still = picture) } }
            }
            delay(if (askCamera) STILL_REFRESH_MS else STILL_REFRESH_OFFLINE_MS)
        }
    }

    /** Each request asks the camera for about 40 seconds of quick stills; it is renewed while needed. */
    private suspend fun askForStills() {
        val previous = requestFileId
        requestFileId = account.call {
            it.createFile(
                name = "stills-$cameraId.json",
                mimeType = "application/json",
                parentId = account.systemFolder(),
                properties = mapOf(
                    LinkLabels.KIND to LinkLabels.KIND_SNAPSHOT_REQUEST,
                    LinkLabels.TO to cameraId,
                ),
                content = "{}".toByteArray(),
            )
        }
        if (previous != null) runCatching { account.call { it.delete(previous) } }
    }

    private fun closePeer() {
        speaker.leave()
        videoTrack.value = null
        remoteAudio = null
        runCatching { channel?.dispose() }
        runCatching { peer?.dispose() }
        runCatching { micTrack?.dispose() }
        runCatching { micSource?.dispose() }
        channel = null
        peer = null
        micTrack = null
        micSource = null
        mutable.update { it.copy(talking = false, callOpen = false, torchOn = false) }
    }

    private companion object {
        const val TAG = "VigilViewerLive"
        const val ANSWER_TIMEOUT_MS = 20_000L
        const val CONNECT_TIMEOUT_MS = 12_000L
        const val RETRY_DIRECT_MS = 60_000L
        const val RETRY_OFFLINE_MS = 30_000L
        const val STILL_REFRESH_MS = 3_000L
        const val STILL_REFRESH_OFFLINE_MS = 15_000L
        const val REQUEST_RENEW_MS = 20_000L
        const val ARMED_SETTLE_MS = 45_000L
        const val SIREN_MS = 30_000L
    }
}
