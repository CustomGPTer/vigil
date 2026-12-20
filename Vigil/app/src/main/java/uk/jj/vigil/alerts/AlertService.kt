// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.alerts

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.jj.vigil.MainActivity
import uk.jj.vigil.R
import uk.jj.vigil.VigilApp
import uk.jj.vigil.core.Alert
import uk.jj.vigil.core.AlertBundler
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.LinkLabels
import uk.jj.vigil.drive.DriveFile
import uk.jj.vigil.drive.NotSignedInException
import uk.jj.vigil.widget.VigilWidget

/**
 * The viewer phone's always-on checker. In the default set-up Google cannot "push" an alert to the
 * phone, so this small background service looks in the user's Drive every few seconds for notes
 * left by the cameras and turns them into notifications. It also notices when a camera that should
 * be watching has gone quiet.
 */
class AlertService : LifecycleService() {

    private val bundler = AlertBundler()
    private val offlineTold = HashSet<String>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var running = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, statusNotification(), type)
        } catch (t: Throwable) {
            Log.e(TAG, "Checker could not start", t)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            lifecycleScope.launch { loop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        super.onDestroy()
    }

    private suspend fun loop() {
        val app = application as VigilApp
        var failures = 0
        var lastCameraCheckMs = 0L
        while (true) {
            try {
                if (app.account.ensureToken()) {
                    checkAlerts(app)
                    val now = System.currentTimeMillis()
                    if (now - lastCameraCheckMs >= CAMERA_CHECK_MS) {
                        lastCameraCheckMs = now
                        checkCameras(app)
                    }
                    failures = 0
                } else {
                    delay(SIGNED_OUT_WAIT_MS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotSignedInException) {
                delay(SIGNED_OUT_WAIT_MS)
            } catch (e: Exception) {
                failures++
                Log.w(TAG, "Alert check failed", e)
            }
            delay(if (failures == 0) CHECK_MS else (CHECK_MS * (1 + failures)).coerceAtMost(120_000))
        }
    }

    private suspend fun checkAlerts(app: VigilApp) {
        var cursor = app.settings.alertCursor()
        if (cursor == 0L) {
            // First run: start from now, by Google's clock, so yesterday's alerts are not replayed.
            app.account.loadEmail()
            cursor = app.account.api.serverTimeMs.takeIf { it > 0 } ?: System.currentTimeMillis()
            app.settings.setAlertCursor(cursor)
            return
        }
        val files: List<DriveFile> = app.account.call {
            it.findByProperties(mapOf(LinkLabels.KIND to LinkLabels.KIND_ALERT), modifiedAfterMs = cursor)
        }.sortedBy { it.modifiedMs }
        if (files.isEmpty()) return

        withWakeLock {
            for (file in files) {
                val alert = runCatching { Alert.decode(String(app.account.call { it.download(file.id) })) }.getOrNull()
                if (alert != null) {
                    val picture = alert.pictureFileId?.let { id ->
                        runCatching {
                            val bytes = app.account.call { it.download(id) }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }.getOrNull()
                    }
                    show(bundler.add(alert), picture)
                }
                if (file.modifiedMs > cursor) cursor = file.modifiedMs
            }
            app.settings.setAlertCursor(cursor)
        }
    }

    /** Tells the user once when a camera that was watching has not been heard from for a while. */
    private suspend fun checkCameras(app: VigilApp) {
        app.viewerRepo.refresh()
        VigilWidget.refresh(app)
        val now = System.currentTimeMillis()
        for (beacon in app.viewerRepo.list.value.cameras) {
            val quietFor = now - beacon.lastSeenMs
            val wentQuiet = beacon.watching && quietFor > OFFLINE_AFTER_MS && quietFor < OFFLINE_FORGET_MS
            if (wentQuiet) {
                val wanted = beacon.config?.alertTypes?.contains(EventType.CAMERA_OFFLINE) ?: true
                if (wanted && offlineTold.add(beacon.id)) {
                    val alert = Alert(
                        id = "offline_${beacon.id}_$now", cameraId = beacon.id, cameraName = beacon.name,
                        types = setOf(EventType.CAMERA_OFFLINE), atMs = now,
                        critical = beacon.config?.criticalTypes?.contains(EventType.CAMERA_OFFLINE) ?: false,
                    )
                    show(bundler.add(alert), app.viewerRepo.list.value.stills[beacon.id])
                }
            } else if (beacon.isOnline(now)) {
                offlineTold.remove(beacon.id)
            }
        }
    }

    private fun show(bundle: AlertBundler.Bundle, picture: Bitmap?) {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!allowed) return
        val open = PendingIntent.getActivity(
            this, bundle.cameraId.hashCode(),
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_OPEN_CAMERA, bundle.cameraId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, if (bundle.critical) VigilApp.CHANNEL_CRITICAL else VigilApp.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_vigil)
            .setContentTitle(bundle.title)
            .setContentText(bundle.text)
            .setWhen(bundle.latest.atMs)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!bundle.announce)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(if (bundle.critical) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
        if (picture != null) {
            builder.setLargeIcon(picture)
            builder.setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as Bitmap?).setSummaryText(bundle.text))
        }
        // A critical alert that must be heard again inside a group needs a fresh notification, because
        // Android will not re-sound one that only changed channel.
        val id = if (bundle.critical) ("critical:" + bundle.cameraId).hashCode() else bundle.cameraId.hashCode()
        runCatching { NotificationManagerCompat.from(this).notify(id, builder.build()) }
    }

    private fun statusNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, VigilApp.CHANNEL_WATCHING)
            .setSmallIcon(R.drawable.ic_stat_vigil)
            .setContentTitle("Vigil alerts are on")
            .setContentText("Checking your cameras for alerts.")
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .build()
    }

    /** Keeps the phone awake just long enough to fetch and show what was found. */
    private suspend fun withWakeLock(block: suspend () -> Unit) {
        val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vigil:alerts").apply { setReferenceCounted(false) }.also { wakeLock = it }
        lock.acquire(30_000)
        try {
            block()
        } finally {
            runCatching { if (lock.isHeld) lock.release() }
        }
    }

    companion object {
        private const val TAG = "VigilAlertService"
        private const val NOTIFICATION_ID = 1002
        private const val ACTION_STOP = "uk.jj.vigil.action.STOP_ALERTS"
        /** Decision 17: alerts within about 10 to 15 seconds. */
        private const val CHECK_MS = 12_000L
        private const val CAMERA_CHECK_MS = 60_000L
        private const val SIGNED_OUT_WAIT_MS = 60_000L
        private const val OFFLINE_AFTER_MS = 5L * 60 * 1000
        /** A camera silent for more than a day was most likely retired, not interfered with. */
        private const val OFFLINE_FORGET_MS = 24L * 60 * 60 * 1000

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, AlertService::class.java)) }
                .onFailure { Log.w(TAG, "Checker start refused", it) }
        }

        fun stop(context: Context) {
            runCatching { context.startService(Intent(context, AlertService::class.java).setAction(ACTION_STOP)) }
        }
    }
}
