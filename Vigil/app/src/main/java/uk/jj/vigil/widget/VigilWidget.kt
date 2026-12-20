// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import uk.jj.vigil.MainActivity
import uk.jj.vigil.R
import uk.jj.vigil.VigilApp

/** The home-screen widget: whether the cameras are armed, and one button to arm or disarm them. */
class VigilWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context)

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_TOGGLE) return
        val app = context.applicationContext as? VigilApp ?: return
        val pending = goAsync()
        app.appScope.launch {
            try {
                val note = withTimeoutOrNull(9_000) { QuickArm.toggle(app) }
                draw(app, note)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val ACTION_TOGGLE = "uk.jj.vigil.action.WIDGET_TOGGLE"

        /** Redraws every widget and the quick-settings tile from what this phone currently knows. */
        fun refresh(context: Context) {
            val app = context.applicationContext as? VigilApp ?: return
            app.appScope.launch { runCatching { draw(app, null) } }
            runCatching { TileService.requestListeningState(context, ComponentName(context, ArmTile::class.java)) }
        }

        private suspend fun draw(app: VigilApp, note: String?) {
            val manager = AppWidgetManager.getInstance(app) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(app, VigilWidget::class.java))
            if (ids.isEmpty()) return
            val state = QuickArm.state(app)

            val views = RemoteViews(app.packageName, R.layout.widget_vigil)
            views.setTextViewText(R.id.widget_headline, state.headline)
            views.setTextViewText(R.id.widget_detail, note ?: state.detail)
            views.setImageViewResource(
                R.id.widget_dot,
                when (state.armed) {
                    true -> R.drawable.widget_dot_armed
                    false -> R.drawable.widget_dot_disarmed
                    null -> R.drawable.widget_dot_idle
                },
            )
            val open = PendingIntent.getActivity(
                app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            views.setOnClickPendingIntent(R.id.widget_root, open)
            if (state.action != null) {
                val toggle = PendingIntent.getBroadcast(
                    app, 1, Intent(app, VigilWidget::class.java).setAction(ACTION_TOGGLE),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                views.setTextViewText(R.id.widget_action, state.action)
                views.setViewVisibility(R.id.widget_action, View.VISIBLE)
                views.setOnClickPendingIntent(R.id.widget_action, toggle)
            } else {
                views.setViewVisibility(R.id.widget_action, View.GONE)
            }
            manager.updateAppWidget(ids, views)
        }
    }
}
