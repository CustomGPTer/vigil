// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.widget

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import uk.jj.vigil.MainActivity
import uk.jj.vigil.VigilApp

/** The quick-settings tile: shows whether the cameras are armed, and arms or disarms them with a tap. */
class ArmTile : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val app = application as? VigilApp ?: return
        app.appScope.launch { runCatching { show(QuickArm.state(app)) } }
    }

    override fun onClick() {
        super.onClick()
        val app = application as? VigilApp ?: return
        // Arming never needs the phone unlocked; disarming does.
        app.appScope.launch {
            val state = QuickArm.state(app)
            if (state.action == null) {
                openApp()
                return@launch
            }
            val press = {
                app.appScope.launch {
                    val note = withTimeoutOrNull(9_000) { QuickArm.toggle(app) }
                    runCatching { show(QuickArm.state(app), note) }
                    VigilWidget.refresh(app)
                }
                Unit
            }
            if (!state.target && isLocked) unlockAndRun(press) else press()
        }
    }

    private fun show(state: QuickState, note: String? = null) {
        val tile = qsTile ?: return
        tile.label = "Vigil"
        tile.state = when {
            state.action == null && state.armed == null -> Tile.STATE_UNAVAILABLE
            state.armed == true -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = note ?: state.headline
        tile.contentDescription = "Vigil: ${state.headline}"
        tile.updateTile()
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        }
    }
}
