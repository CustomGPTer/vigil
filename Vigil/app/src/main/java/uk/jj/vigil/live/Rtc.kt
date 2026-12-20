// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.live

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shared set-up for the direct link between phones. The link is peer to peer and encrypted end to
 * end; the only outside help is a public address-discovery service (STUN) that never sees any video
 * or sound.
 */
object Rtc {
    private var factory: PeerConnectionFactory? = null
    private var eglBase: EglBase? = null

    @Synchronized
    fun factory(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        val app = context.applicationContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions(),
        )
        val egl = EglBase.create().also { eglBase = it }
        val audio = JavaAudioDeviceModule.builder(app)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        val created = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        factory = created
        return created
    }

    @Synchronized
    fun egl(context: Context): EglBase.Context {
        factory(context)
        return eglBase!!.eglBaseContext
    }

    fun configuration(): PeerConnection.RTCConfiguration {
        val servers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
        )
        return PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
    }
}

/** A [PeerConnection.Observer] with nothing to do by default, so callers override only what they need. */
open class PeerEvents : PeerConnection.Observer {
    /** Completes when every network route has been found, so the description can be sent in one go. */
    val gathered = CompletableDeferred<Unit>()

    override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
        if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
    }
    override fun onIceCandidate(candidate: IceCandidate?) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
    override fun onAddStream(stream: MediaStream?) = Unit
    override fun onRemoveStream(stream: MediaStream?) = Unit
    override fun onDataChannel(channel: DataChannel?) = Unit
    override fun onRenegotiationNeeded() = Unit
}

private class SdpResult<T>(private val onDone: (Result<T>) -> Unit, private val value: (SessionDescription?) -> T) : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription?) = onDone(Result.success(value(description)))
    override fun onSetSuccess() = onDone(Result.success(value(null)))
    override fun onCreateFailure(error: String?) = onDone(Result.failure(IllegalStateException(error ?: "Could not create description")))
    override fun onSetFailure(error: String?) = onDone(Result.failure(IllegalStateException(error ?: "Could not apply description")))
}

suspend fun PeerConnection.offer(): SessionDescription = suspendCancellableCoroutine { c ->
    createOffer(SdpResult({ r -> if (c.isActive) r.fold({ c.resume(it) }, { c.resumeWithException(it) }) }, { it!! }), MediaConstraints())
}

suspend fun PeerConnection.answer(): SessionDescription = suspendCancellableCoroutine { c ->
    createAnswer(SdpResult({ r -> if (c.isActive) r.fold({ c.resume(it) }, { c.resumeWithException(it) }) }, { it!! }), MediaConstraints())
}

suspend fun PeerConnection.applyLocal(description: SessionDescription): Unit = suspendCancellableCoroutine { c ->
    setLocalDescription(SdpResult<Unit>({ r -> if (c.isActive) r.fold({ c.resume(Unit) }, { c.resumeWithException(it) }) }, { }), description)
}

suspend fun PeerConnection.applyRemote(description: SessionDescription): Unit = suspendCancellableCoroutine { c ->
    setRemoteDescription(SdpResult<Unit>({ r -> if (c.isActive) r.fold({ c.resume(Unit) }, { c.resumeWithException(it) }) }, { }), description)
}

/**
 * The finished local description, including every route found within [timeoutMs]. Sending it whole
 * means the two phones need to exchange only one message each way.
 */
suspend fun PeerConnection.completeLocalDescription(events: PeerEvents, timeoutMs: Long = 4_000): String {
    withTimeoutOrNull(timeoutMs) { events.gathered.await() }
    return localDescription?.description ?: error("No local description")
}

/** Sends call audio to the loudspeaker for the length of a live session, then puts things back. */
class SpeakerRoute(context: Context) {
    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var active = false
    private var previousMode = AudioManager.MODE_NORMAL

    @Suppress("DEPRECATION") // Speakerphone switch is the only route control before Android 12.
    @Synchronized
    fun enter() {
        if (active) return
        active = true
        previousMode = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { runCatching { audio.setCommunicationDevice(it) } }
        } else {
            audio.isSpeakerphoneOn = true
        }
    }

    @Suppress("DEPRECATION")
    @Synchronized
    fun leave() {
        if (!active) return
        active = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audio.clearCommunicationDevice() }
        } else {
            audio.isSpeakerphoneOn = false
        }
        audio.mode = previousMode
    }
}
