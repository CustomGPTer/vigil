// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.widget

import kotlinx.coroutines.flow.first
import uk.jj.vigil.VigilApp
import uk.jj.vigil.camera.EngineHub
import uk.jj.vigil.core.CameraBeacon
import uk.jj.vigil.core.LiveMessage
import uk.jj.vigil.core.PhoneRole
import uk.jj.vigil.core.Role

/** What the home-screen widget and the quick-settings tile show. */
data class QuickState(
    val headline: String,
    val detail: String,
    /** true armed, false disarmed, null when there is nothing to arm. */
    val armed: Boolean?,
    /** The label for the arm button, or null when this phone may not (or cannot) change it. */
    val action: String?,
    /** What pressing the button will do: true arms, false disarms. */
    val target: Boolean = true,
)

/** One-tap arming from outside the app. The summary rules are pure and unit tested. */
object QuickArm {

    fun forViewer(cameras: List<CameraBeacon>, fullControl: Boolean): QuickState {
        if (cameras.isEmpty()) return QuickState("No cameras yet", "Open Vigil to add one", null, null)
        val count = if (cameras.size == 1) cameras[0].name else "${cameras.size} cameras"
        val armedCount = cameras.count { it.armed && !it.paused }
        val allArmed = armedCount == cameras.size
        val headline = when {
            allArmed -> "Armed"
            armedCount == 0 -> "Disarmed"
            else -> "$armedCount of ${cameras.size} armed"
        }
        // One press makes them all the same: arm if any is not armed, otherwise disarm.
        val target = !allArmed
        val action = if (!fullControl) null else if (target) (if (cameras.size == 1) "Arm" else "Arm all") else (if (cameras.size == 1) "Disarm" else "Disarm all")
        return QuickState(headline, count, allArmed, action, target)
    }

    fun forCamera(name: String, running: Boolean, armed: Boolean, paused: Boolean, pinSet: Boolean): QuickState {
        if (!running) return QuickState("Stopped", name, null, null)
        val headline = when {
            paused -> "Paused while you are home"
            armed -> "Watching"
            else -> "Disarmed"
        }
        // Disarming from outside the app would step round the camera phone's PIN, so it is only offered without one.
        val action = when {
            !armed -> "Arm"
            pinSet -> null
            else -> "Disarm"
        }
        return QuickState(headline, name, armed, action, target = !armed)
    }

    suspend fun state(app: VigilApp): QuickState = when (app.settings.role.first()) {
        Role.VIEWER -> forViewer(app.settings.knownCameras(), app.settings.lastRole() == PhoneRole.FULL)
        Role.CAMERA -> {
            val cfg = app.settings.currentCamera()
            val state = EngineHub.state.value
            forCamera(cfg.name, state.running, state.armed, state.paused, app.settings.pinHash.first() != null)
        }
        Role.NONE -> QuickState("Vigil", "Open to set up", null, null)
    }

    /** Presses the arm button. Returns a short note for the user if it could not be done. */
    suspend fun toggle(app: VigilApp): String? {
        val current = state(app)
        if (current.action == null) return "Open Vigil to change this"
        val arm = current.target
        return when (app.settings.role.first()) {
            Role.CAMERA -> {
                EngineHub.engine?.armManually(arm)
                app.settings.updateCamera { it.copy(armed = arm) }
                null
            }
            Role.VIEWER -> {
                val cameras = app.settings.knownCameras()
                var failed = false
                for (camera in cameras) {
                    val sent = runCatching { app.viewerRepo.sendCommand(camera.id, LiveMessage(LiveMessage.ARM, on = arm)) }.isSuccess
                    if (!sent) failed = true
                }
                if (failed) return "Could not reach your cameras. Check the connection"
                // Show the new state straight away; the cameras confirm it within a few seconds.
                app.settings.setKnownCameras(cameras.map { it.copy(armed = arm) })
                null
            }
            Role.NONE -> "Open Vigil to set up"
        }
    }
}
