// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import uk.jj.vigil.camera.CameraEngine
import uk.jj.vigil.camera.EngineHub
import uk.jj.vigil.core.LinkJson
import uk.jj.vigil.core.LiveMessage
import uk.jj.vigil.core.SignalAnswer
import uk.jj.vigil.core.SignalOffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * The camera phone's end of live view. It answers a viewer's request, sends it the same picture that
 * is being recorded (masks, date stamp and all), plays the viewer's voice through the loudspeaker and
 * carries out the short instructions the viewer sends.
 */
class CameraLive(
    private val context: Context,
    private val engine: CameraEngine,
    private val onInstruction: (LiveMessage) -> Unit,
) {
    private class Session(val id: String, val peer: PeerConnection, val createdMs: Long) {
        @Volatile var lastPingMs = 0L
        @Volatile var connected = false
        @Volatile var channel: DataChannel? = null
    }

    private val factory = Rtc.factory(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = ConcurrentHashMap<String, Session>()
    private val mediaLock = Mutex()
    private val speaker = SpeakerRoute(context)

    private var helper: SurfaceTextureHelper? = null
    private var surface: Surface? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null

    init {
        scope.launch {
            while (isActive) {
                delay(5_000)
                reapIdleSessions()
            }
        }
    }

    val viewerCount: Int get() = sessions.size

    /** Answers a viewer's request. Returns null when a link cannot be offered right now. */
    suspend fun accept(offer: SignalOffer): SignalAnswer? {
        if (sessions.containsKey(offer.session)) return null
        if (sessions.size >= MAX_VIEWERS) {
            Log.w(TAG, "Too many viewers; ignoring request")
            return null
        }
        if (!mediaLock.withLock { startMedia() }) return null

        val session: Session
        val events = object : PeerEvents() {
            override fun onDataChannel(channel: DataChannel?) {
                channel ?: return
                sessions[offer.session]?.channel = channel
                channel.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(previous: Long) = Unit
                    override fun onStateChange() = Unit
                    override fun onMessage(buffer: DataChannel.Buffer) {
                        if (buffer.binary) return
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        handle(offer.session, String(bytes, StandardCharsets.UTF_8))
                    }
                })
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                        sessions[offer.session]?.let {
                            it.connected = true
                            it.lastPingMs = SystemClock.elapsedRealtime()
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.CLOSED ->
                        scope.launch { close(offer.session) }
                    else -> Unit
                }
            }
        }

        val peer = factory.createPeerConnection(Rtc.configuration(), events) ?: return null
        session = Session(offer.session, peer, SystemClock.elapsedRealtime())
        sessions[offer.session] = session
        return try {
            videoTrack?.let { peer.addTrack(it, listOf(STREAM)) }
            audioTrack?.let { peer.addTrack(it, listOf(STREAM)) }
            peer.applyRemote(SessionDescription(SessionDescription.Type.OFFER, offer.sdp))
            peer.applyLocal(peer.answer())
            speaker.enter()
            SignalAnswer(offer.session, peer.completeLocalDescription(events))
        } catch (t: Throwable) {
            Log.w(TAG, "Could not answer viewer", t)
            close(offer.session)
            null
        }
    }

    fun release() {
        scope.cancel()
        sessions.keys.toList().forEach { closeNow(it) }
        stopMedia()
    }

    // ------------------------------------------------------------------------------ sessions

    private fun handle(sessionId: String, text: String) {
        val message = LinkJson.message(text) ?: return
        val session = sessions[sessionId] ?: return
        session.lastPingMs = SystemClock.elapsedRealtime()
        when (message.type) {
            LiveMessage.PING -> Unit
            else -> onInstruction(message)
        }
    }

    private suspend fun reapIdleSessions() {
        val now = SystemClock.elapsedRealtime()
        for (session in sessions.values.toList()) {
            val silent = session.connected && now - session.lastPingMs > PING_TIMEOUT_MS
            val neverConnected = !session.connected && now - session.createdMs > CONNECT_TIMEOUT_MS
            if (silent || neverConnected) close(session.id)
        }
    }

    private suspend fun close(sessionId: String) {
        closeNow(sessionId)
        mediaLock.withLock { if (sessions.isEmpty()) stopMedia() }
    }

    private fun closeNow(sessionId: String) {
        val session = sessions.remove(sessionId) ?: return
        runCatching { session.channel?.dispose() }
        runCatching { session.peer.dispose() }
    }

    // --------------------------------------------------------------------------------- media

    private fun startMedia(): Boolean {
        if (videoTrack != null) return true
        val picture = EngineHub.state.value.pictureSize ?: return false
        val size = liveSize(picture)
        return try {
            val textureHelper = SurfaceTextureHelper.create("vigil-live", Rtc.egl(context))
            textureHelper.setTextureSize(size.width, size.height)
            val source = factory.createVideoSource(false)
            textureHelper.startListening { frame -> source.capturerObserver.onFrameCaptured(frame) }
            source.capturerObserver.onCapturerStarted(true)
            val target = Surface(textureHelper.surfaceTexture)
            engine.attachLive(target, size.width, size.height)

            helper = textureHelper
            surface = target
            videoSource = source
            videoTrack = factory.createVideoTrack("vigil-video", source)

            val micAllowed = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (micAllowed) {
                audioSource = factory.createAudioSource(MediaConstraints())
                audioTrack = factory.createAudioTrack("vigil-audio", audioSource)
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Live picture could not start", t)
            stopMedia()
            false
        }
    }

    private fun stopMedia() {
        engine.detachLive()
        runCatching { videoSource?.capturerObserver?.onCapturerStopped() }
        runCatching { helper?.stopListening() }
        runCatching { videoTrack?.dispose() }
        runCatching { videoSource?.dispose() }
        runCatching { audioTrack?.dispose() }
        runCatching { audioSource?.dispose() }
        runCatching { surface?.release() }
        runCatching { helper?.dispose() }
        videoTrack = null
        videoSource = null
        audioTrack = null
        audioSource = null
        surface = null
        helper = null
        speaker.leave()
    }

    /** Live view is sent at up to 1280 on the long side; the link lowers it further when it has to. */
    private fun liveSize(picture: Size): Size {
        val longSide = maxOf(picture.width, picture.height)
        val scale = if (longSide > LIVE_LONG_SIDE) LIVE_LONG_SIDE.toFloat() / longSide else 1f
        return Size(even((picture.width * scale).toInt()), even((picture.height * scale).toInt()))
    }

    private fun even(v: Int) = (v / 2 * 2).coerceAtLeast(2)

    private companion object {
        const val TAG = "VigilCameraLive"
        const val STREAM = "vigil"
        const val MAX_VIEWERS = 3
        const val LIVE_LONG_SIDE = 1280
        const val PING_TIMEOUT_MS = 25_000L
        const val CONNECT_TIMEOUT_MS = 40_000L
    }
}
