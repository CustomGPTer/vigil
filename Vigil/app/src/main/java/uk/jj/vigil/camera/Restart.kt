// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings as SystemSettings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import uk.jj.vigil.MainActivity
import uk.jj.vigil.R
import uk.jj.vigil.VigilApp
import uk.jj.vigil.alerts.AlertService
import uk.jj.vigil.alerts.HomeGeofence
import uk.jj.vigil.core.Role

/**
 * Gets Vigil going again after the phone restarts, the app is updated, or Android stops it.
 *
 * Android 14 and later will not let an app switch the camera on from the background, so there the
 * app is brought to the front first (which needs the "display over other apps" permission). If that
 * is not allowed either, a notification asks the user to tap to resume.
 */
object Restart {
    const val EXTRA_RESUME_CAMERA = "uk.jj.vigil.extra.RESUME_CAMERA"
    private const val TAG = "VigilRestart"
    private const val NOTIFICATION_ID = 1003

    fun cameraFromBackground(context: Context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                CameraService.start(context)
                return
            } catch (t: Throwable) {
                Log.w(TAG, "Direct restart refused", t)
            }
        }
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_RESUME_CAMERA, true)
        if (SystemSettings.canDrawOverlays(context)) {
            try {
                context.startActivity(open)
                return
            } catch (t: Throwable) {
                Log.w(TAG, "Could not bring the app forward", t)
            }
        }
        askUserToResume(context, open)
    }

    private fun askUserToResume(context: Context, open: Intent) {
        val tap = PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, VigilApp.CHANNEL_PROBLEMS)
            .setSmallIcon(R.drawable.ic_stat_vigil)
            .setContentTitle("Vigil camera has stopped")
            .setContentText("Tap to start watching again.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build()
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed) runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification) }
    }
}

/** Runs when the phone finishes starting up or Vigil has just been updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as? VigilApp ?: return
        // Reading two saved settings is quick; a broadcast receiver is allowed a few seconds.
        runBlocking {
            withTimeoutOrNull(4_000) {
                when (app.settings.role.first()) {
                    Role.CAMERA -> if (app.settings.watching.first()) Restart.cameraFromBackground(context)
                    Role.VIEWER -> {
                        if (app.settings.viewerAlerts.first()) AlertService.start(context)
                        // Android forgets registered places when the phone restarts.
                        app.settings.homeLocation.first()?.let { HomeGeofence.register(context, it) }
                    }
                    Role.NONE -> Unit
                }
            }
        }
    }
}
