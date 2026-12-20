// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.media.MediaFormat
import kotlinx.coroutines.flow.first
import uk.jj.vigil.BuildConfig
import uk.jj.vigil.camera.ai.AiDescriber
import uk.jj.vigil.camera.encode.EncodedSample
import uk.jj.vigil.camera.encode.EncoderSink
import uk.jj.vigil.camera.links.H264
import uk.jj.vigil.camera.links.RtspServer
import uk.jj.vigil.camera.links.Webhook
import uk.jj.vigil.core.LinksOut
import uk.jj.vigil.widget.VigilWidget
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import uk.jj.vigil.MainActivity
import uk.jj.vigil.R
import uk.jj.vigil.VigilApp
import uk.jj.vigil.camera.timelapse.TimelapseMaker
import uk.jj.vigil.core.DeterrentAction
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.LiveMessage
import uk.jj.vigil.core.Roles
import uk.jj.vigil.live.AlertPublisher
import uk.jj.vigil.live.CameraLink
import uk.jj.vigil.live.CameraLive
import uk.jj.vigil.live.LanServer

/**
 * Keeps the camera running while the app is not on screen. Android requires a visible notification
 * for this; it also shows what the camera is doing at a glance.
 */
class CameraService : LifecycleService() {

    private var engine: CameraEngine? = null
    private var live: CameraLive? = null
    private var link: CameraLink? = null
    private var linkJob: Job? = null
    private var timelapseJob: Job? = null
    private var stream: RtspServer? = null
    private var streamPassword: String? = null
    private var lan: LanServer? = null
    private var deterrents: Deterrents? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            shutDown()
            return START_NOT_STICKY
        }
        if (!hasPermission(Manifest.permission.CAMERA)) {
            Log.w(TAG, "Camera permission missing; not starting")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val notification = buildNotification("Starting…")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                if (hasPermission(Manifest.permission.RECORD_AUDIO)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            } else {
                // Android 10 has no camera or microphone service types.
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            // Recent Android versions refuse to start a camera while the app is not on screen (after a
            // restart or a crash). Bring the app forward instead, or ask the user to tap.
            Log.e(TAG, "Could not enter the foreground", t)
            Restart.cameraFromBackground(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (engine == null) {
            acquireLocks()
            watchNetwork()
            val app = application as VigilApp
            val started = CameraEngine(this, this, app.settings, app.eventStore).also { it.start() }
            engine = started
            val liveView = CameraLive(this, started) { message -> onInstruction(message) }
            live = liveView
            val deterrent = Deterrents(this, started)
            deterrents = deterrent
            val publisher = AlertPublisher(app.account, app.settings) { alert ->
                // Tell the user's own web address, if they have set one.
                val links = app.settings.linksOut.first()
                if (links.webhookReady) {
                    // Sent on its own, so a slow or dead address can never hold up the alert itself.
                    lifecycleScope.launch {
                        Webhook.send(links.webhookUrl, links.webhookSecret, Webhook.body(alert, BuildConfig.VERSION_NAME), BuildConfig.VERSION_NAME)
                    }
                }
            }
            lifecycleScope.launch { publisher.run() }
            val describer = AiDescriber(lifecycleScope, app.settings) { id, text ->
                app.eventNotes[id] = text
                while (app.eventNotes.size > 200) app.eventNotes.remove(app.eventNotes.keys.first())
                publisher.note(id, text)
            }
            lifecycleScope.launch { app.settings.ai.collect { describer.options = it } }
            lifecycleScope.launch { app.settings.camera.collect { deterrent.ownVoice = it.ownVoice } }
            lifecycleScope.launch { app.settings.linksOut.collect { applyStream(started, it) } }
            started.listener = object : EngineListener {
                override fun onEvent(id: String, types: Set<EventType>, picture: Bitmap?) {
                    publisher.event(id, types, picture)
                    describer.consider(id, types, picture)
                }
                override fun onNotice(type: EventType, picture: Bitmap?) = publisher.notice(type, picture)
                override fun onDeterrent(action: DeterrentAction, warningText: String) = deterrent.run(action, warningText)
            }
            val cameraLink = CameraLink(this, app.account, app.settings, started, liveView, app.phones) { message -> onInstruction(message) }
            link = cameraLink
            linkJob = lifecycleScope.launch { cameraLink.run() }
            lifecycleScope.launch {
                // The same-Wi-Fi shortcut: lets a viewer on this network link in about a second.
                val config = app.settings.currentCamera()
                val key = app.settings.lanKey()
                if (engine === started) {
                    lan = LanServer(this@CameraService, config.id, key) { offer -> liveView.accept(offer) }.also { it.start() }
                }
            }
            timelapseJob = lifecycleScope.launch { TimelapseMaker(this@CameraService, started, app.uploader, app.settings).run() }
            lifecycleScope.launch { app.settings.setWatching(true) }
            // The uploader itself runs for the life of the app (see VigilApp); a new clip just nudges it.
            app.uploader.kick()
            lifecycleScope.launch {
                EngineHub.state.map { it.lastEvent?.id }.distinctUntilChanged().collect { id ->
                    if (id != null) app.uploader.kick()
                }
            }
            lifecycleScope.launch {
                EngineHub.state
                    .map { statusLine(it) }
                    .distinctUntilChanged()
                    .collect { line ->
                        val manager = getSystemService(android.app.NotificationManager::class.java)
                        manager.notify(NOTIFICATION_ID, buildNotification(line))
                        VigilWidget.refresh(this@CameraService)
                    }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopCamera()
        super.onDestroy()
    }

    /** Starts, restarts or stops the password-protected video stream for the local network. */
    private suspend fun applyStream(engine: CameraEngine, links: LinksOut) {
        val wanted = if (links.streamReady) links.streamPassword else null
        if (wanted == streamPassword && (wanted == null) == (stream == null)) return
        engine.setVideoTap(null)
        val old = stream
        stream = null
        streamPassword = wanted
        // Opening and closing network sockets is kept off the main thread.
        withContext(Dispatchers.IO) { old?.stop() }
        if (wanted == null) return
        try {
            val server = RtspServer(LinksOut.STREAM_PORT, LinksOut.STREAM_USER, wanted)
            withContext(Dispatchers.IO) { server.start() }
            stream = server
            engine.setVideoTap(object : EncoderSink {
                override fun onVideoFormat(format: MediaFormat) {
                    // The encoder's two set-up units, each behind a start code.
                    val sps = format.getByteBuffer("csd-0")?.let { bytes(it) }?.let { H264.split(it).firstOrNull() }
                    val pps = format.getByteBuffer("csd-1")?.let { bytes(it) }?.let { H264.split(it).firstOrNull() }
                    if (sps != null && pps != null) server.setParameterSets(sps, pps)
                }
                override fun onAudioFormat(format: MediaFormat) = Unit
                override fun onSample(sample: EncodedSample) = server.onFrame(sample.data, sample.ptsUs, sample.keyFrame)
                override fun onEncoderError(error: Throwable) = Unit
            })
        } catch (t: Throwable) {
            Log.w(TAG, "The local stream could not be started", t)
            stream = null
        }
    }

    private fun bytes(buffer: java.nio.ByteBuffer): ByteArray = buffer.duplicate().let { copy -> ByteArray(copy.remaining()).also { copy.get(it) } }

    /** Shuts everything down in order: tell viewers, end live links, then stop the camera. */
    private fun stopCamera() {
        engine?.setVideoTap(null)
        stream?.stop()
        stream = null
        streamPassword = null
        linkJob?.cancel()
        linkJob = null
        timelapseJob?.cancel()
        timelapseJob = null
        lan?.stop()
        lan = null
        val cameraLink = link
        link = null
        if (cameraLink != null) {
            runBlocking { withTimeoutOrNull(2_500) { cameraLink.sayGoodbye() } }
        }
        live?.release()
        live = null
        deterrents?.release()
        deterrents = null
        engine?.stop()
        engine = null
        releaseLocks()
        unwatchNetwork()
    }

    /** A short instruction from a viewer, over the direct link or left in Drive. May arrive on any thread. */
    private fun onInstruction(message: LiveMessage) {
        val app = application as VigilApp
        val sender = message.from
        if (sender != null && !app.phones.knows(sender)) {
            // A phone this camera has not heard of may simply be new: look once more before deciding.
            lifecycleScope.launch {
                runCatching { app.phones.refresh(join = false) }
                act(message)
            }
        } else {
            act(message)
        }
    }

    private fun act(message: LiveMessage) {
        val app = application as VigilApp
        val settings = app.settings
        // A view-only phone may watch and listen; anything else it sends is ignored.
        if (!Roles.allows(app.phones.roleOf(message.from), message.type)) return
        when (message.type) {
            LiveMessage.SAY -> message.text?.let { deterrents?.speak(it) }
            LiveMessage.WARN -> lifecycleScope.launch { deterrents?.warn(settings.currentCamera().warningText) }
            LiveMessage.SIREN -> deterrents?.siren(message.on == true)
            LiveMessage.FLASH -> engine?.flashTorch()
            LiveMessage.TORCH -> engine?.setTorchManual(message.on == true)
            LiveMessage.SWITCH_LENS -> lifecycleScope.launch { settings.updateCamera { it.copy(useFrontLens = !it.useFrontLens) } }
            LiveMessage.ARM -> message.on?.let { armed ->
                engine?.armManually(armed)
                lifecycleScope.launch { settings.updateCamera { it.copy(armed = armed) } }
            }
        }
    }

    private fun shutDown() {
        val app = application as VigilApp
        // Record the user's choice before the service goes away so a reboot does not restart it.
        runBlocking { app.settings.setWatching(false) }
        stopCamera()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun statusLine(state: EngineState): String = when {
        state.error != null -> "Problem: ${state.error}"
        state.recordingEvent -> "Recording: ${EventType.headline(state.currentTypes).label}"
        state.paused -> "Paused while you are home. Nothing is being recorded"
        !state.armed -> "Disarmed. Live view only"
        else -> "Watching"
    }

    private fun buildNotification(line: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, VigilApp.CHANNEL_WATCHING)
            .setSmallIcon(R.drawable.ic_stat_vigil)
            .setContentTitle("Vigil camera")
            .setContentText(line)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .build()
    }

    // The camera has to run for as long as the user leaves it watching, so the wake lock has no
    // time limit; it is always released in onDestroy and when the user stops the camera.
    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION") // High-performance Wi-Fi lock keeps uploads alive with the screen off.
    private fun acquireLocks() {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vigil:camera").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "vigil:camera")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        wifiLock = null
    }

    /** Starts an upload pass as soon as a connection comes back or the phone moves on to Wi-Fi. */
    private fun watchNetwork() {
        val manager = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val app = application as VigilApp
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            private var wasWifi: Boolean? = null
            override fun onAvailable(network: android.net.Network) = app.uploader.kick()
            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                val wifi = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
                if (wifi != wasWifi) {
                    wasWifi = wifi
                    app.uploader.kick()
                }
            }
        }
        if (runCatching { manager.registerDefaultNetworkCallback(callback) }.isSuccess) networkCallback = callback
    }

    private fun unwatchNetwork() {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "VigilService"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "uk.jj.vigil.action.STOP_CAMERA"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, CameraService::class.java))
        }

        fun stop(context: Context) {
            // Delivered as a command so the service can shut the camera down in order.
            context.startService(Intent(context, CameraService::class.java).setAction(ACTION_STOP))
        }
    }
}
