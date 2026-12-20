// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.alerts

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import uk.jj.vigil.VigilApp
import uk.jj.vigil.core.HomeLocation
import uk.jj.vigil.core.LinkLabels

/**
 * Arm-when-away. The viewer phone asks Android to tell it when it enters or leaves the place the
 * user marked as home. Android does the watching, so this uses very little battery. The location
 * itself never leaves the phone: all a camera is told is "home" or "away".
 */
object HomeGeofence {
    private const val TAG = "VigilHome"
    private const val ID = "vigil-home"

    fun hasPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val background = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine && background
    }

    /** Where the phone is now, for "set home to here". Null if it cannot be found. */
    @SuppressLint("MissingPermission") // Callers check for the location permission first.
    suspend fun currentLocation(context: Context): HomeLocation? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        return try {
            val location = withTimeoutOrNull(20_000) {
                LocationServices.getFusedLocationProviderClient(context)
                    .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null).await()
            }
            location?.let { HomeLocation(it.latitude, it.longitude) }
        } catch (t: Throwable) {
            Log.w(TAG, "Location not available", t)
            null
        }
    }

    @SuppressLint("MissingPermission") // Guarded by hasPermission.
    fun register(context: Context, home: HomeLocation) {
        if (!hasPermission(context)) return
        val fence = Geofence.Builder()
            .setRequestId(ID)
            .setCircularRegion(home.latitude, home.longitude, home.radiusMetres.coerceIn(80f, 1000f))
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
            .build()
        val request = GeofencingRequest.Builder()
            // Report where the phone is at the moment of registering too, so cameras know straight away.
            .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_EXIT)
            .addGeofence(fence)
            .build()
        LocationServices.getGeofencingClient(context).addGeofences(request, pendingIntent(context))
            .addOnFailureListener { Log.w(TAG, "Home could not be registered", it) }
    }

    fun unregister(context: Context) {
        LocationServices.getGeofencingClient(context).removeGeofences(listOf(ID))
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        return PendingIntent.getBroadcast(context, 0, Intent(context, GeofenceReceiver::class.java), flags)
    }
}

/** Android calls this when the phone arrives at or leaves home. */
class GeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) return
        val home = when (event.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> true
            Geofence.GEOFENCE_TRANSITION_EXIT -> false
            else -> return
        }
        val app = context.applicationContext as? VigilApp ?: return
        val pending = goAsync()
        app.appScope.launch {
            try {
                withTimeoutOrNull(9_000) { Presence.tellCameras(app, home) }
            } catch (t: Throwable) {
                Log.w("VigilHome", "Could not tell the cameras", t)
            } finally {
                pending.finish()
            }
        }
    }
}

/** Leaves a standing "home" or "away" note for each camera in the user's Drive. */
object Presence {
    /** Takes this phone's notes away again, when the user removes their home location. */
    suspend fun forget(app: VigilApp) {
        if (!app.account.ensureToken()) return
        val device = app.settings.deviceId()
        val mine = app.account.call { it.findByProperties(mapOf(LinkLabels.KIND to LinkLabels.KIND_PRESENCE, "device" to device)) }
        for (file in mine) runCatching { app.account.call { it.delete(file.id) } }
    }

    suspend fun tellCameras(app: VigilApp, home: Boolean) {
        if (!app.account.ensureToken()) return
        val cameras = app.viewerRepo.list.value.cameras.ifEmpty { app.settings.knownCameras() }
        if (cameras.isEmpty()) return
        val device = app.settings.deviceId()
        val folder = app.account.systemFolder()
        val content = (if (home) "{\"home\":true}" else "{\"home\":false}").toByteArray()
        for (camera in cameras) {
            val labels = mapOf(LinkLabels.KIND to LinkLabels.KIND_PRESENCE, LinkLabels.TO to camera.id, "device" to device)
            val existing = app.account.call { it.findByProperties(labels) }.firstOrNull()
            if (existing != null) {
                app.account.call { it.updateContent(existing.id, "application/json", content) }
            } else {
                app.account.call { it.createFile("presence-$device-${camera.id}.json", "application/json", folder, labels, content) }
            }
        }
    }
}
