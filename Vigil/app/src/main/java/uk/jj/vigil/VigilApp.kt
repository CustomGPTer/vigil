// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import uk.jj.vigil.core.EventStore
import uk.jj.vigil.core.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uk.jj.vigil.drive.DriveAccount
import uk.jj.vigil.drive.Uploader
import uk.jj.vigil.live.ClipLibrary
import uk.jj.vigil.live.PhoneRegistry
import uk.jj.vigil.live.ViewerRepo
import java.io.File

/** Application object: holds the few long-lived pieces the rest of the app shares. */
class VigilApp : Application() {

    lateinit var settings: Settings
        private set

    /** The camera phone's own event clips and index. */
    val eventStore: EventStore by lazy {
        EventStore(File(getExternalFilesDir(null) ?: filesDir, "events"))
    }

    /** Long-lived work that must outlast any one screen, such as tidying up after a live session. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The Google sign-in on this phone, shared by everything that talks to Drive. */
    val account: DriveAccount by lazy { DriveAccount(this, settings) }

    /** Sends finished clips to Google Drive. */
    /** One-line descriptions from the optional AI helper, by event id. */
    val eventNotes = java.util.concurrent.ConcurrentHashMap<String, String>()
    val uploader: Uploader by lazy {
        Uploader(
            account, settings, eventStore, eventNotes,
            onWifi = { onWifi() },
            isCamera = { settings.role.first() == uk.jj.vigil.core.Role.CAMERA },
        )
    }

    /** True when the phone's connection right now is Wi-Fi or a cable, not mobile data. */
    fun onWifi(): Boolean {
        val manager = getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps = manager.getNetworkCapabilities(manager.activeNetwork ?: return false) ?: return false
        return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /** The viewer's list of cameras. */
    val viewerRepo: ViewerRepo by lazy { ViewerRepo(account, settings) }
    val library: ClipLibrary by lazy { ClipLibrary(this, account, settings) }
    val phones: PhoneRegistry by lazy { PhoneRegistry(account, settings) }

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        createChannels()
        // Clips are sent for as long as the app is alive, whether or not the camera is watching at the
        // time, so anything recorded before sign-in goes up as soon as the user signs in.
        appScope.launch { uploader.run() }
        watchNetwork()
    }

    /** Tries the uploads again the moment a connection appears, or the phone moves on to Wi-Fi. */
    private fun watchNetwork() {
        val manager = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        runCatching {
            manager.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                private var wasWifi: Boolean? = null
                override fun onAvailable(network: android.net.Network) = uploader.kick()
                override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                    val wifi = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
                    if (wifi != wasWifi) {
                        wasWifi = wifi
                        uploader.kick()
                    }
                }
            })
        }
    }

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        val watching = NotificationChannel(CHANNEL_WATCHING, "Running in the background", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while this phone is working as a camera or checking for alerts."
            setShowBadge(false)
        }
        val alerts = NotificationChannel(CHANNEL_ALERTS, "Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Something a camera has seen or heard."
            enableVibration(true)
        }
        // Critical alerts play on the alarm channel, which a phone on silent still sounds. To also get
        // through Do Not Disturb the user can allow that for this channel in Android's settings.
        val critical = NotificationChannel(CHANNEL_CRITICAL, "Critical alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Alerts you chose to hear even when the phone is on silent."
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 600, 250, 600, 250, 600)
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
            )
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        val problems = NotificationChannel(CHANNEL_PROBLEMS, "Problems", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "A camera has stopped or needs attention."
        }
        manager.createNotificationChannels(listOf(watching, alerts, critical, problems))
    }

    companion object {
        const val CHANNEL_WATCHING = "watching"
        const val CHANNEL_ALERTS = "alerts"
        const val CHANNEL_CRITICAL = "critical"
        const val CHANNEL_PROBLEMS = "problems"
    }
}
