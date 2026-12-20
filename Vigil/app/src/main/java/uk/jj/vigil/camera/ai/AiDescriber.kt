// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.ai

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.vigil.core.AiOptions
import uk.jj.vigil.core.AlertRules
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.Settings
import java.io.ByteArrayOutputStream

/**
 * Asks the optional AI helper to describe an event, once per event and no more often than every
 * [MIN_GAP_MS], so a busy day cannot run up a large bill on the user's key.
 */
class AiDescriber(
    private val scope: CoroutineScope,
    private val settings: Settings,
    private val onDescription: (eventId: String, text: String) -> Unit,
) {
    @Volatile var options: AiOptions = AiOptions()
    private val asked = LinkedHashSet<String>()
    private var lastAskMs = 0L

    /** Called when an event starts or more is recognised in it. Returns straight away. */
    fun consider(eventId: String, types: Set<EventType>, picture: Bitmap?) {
        val current = options
        if (!current.ready || picture == null) return
        val now = SystemClock.elapsedRealtime()
        synchronized(asked) {
            if (eventId in asked || (lastAskMs != 0L && now - lastAskMs < MIN_GAP_MS)) return
            asked += eventId
            while (asked.size > 100) asked.remove(asked.first())
            lastAskMs = now
        }
        scope.launch {
            try {
                // Only events the user would be told about are worth describing.
                if (AlertRules.alertable(settings.currentCamera(), types).isEmpty()) return@launch
                val jpeg = withContext(Dispatchers.Default) {
                    ByteArrayOutputStream(64 * 1024).also { picture.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
                }
                onDescription(eventId, AiHelper.describe(current, jpeg))
            } catch (e: AiException) {
                Log.w(TAG, "No description: ${e.message}")
            } catch (e: Exception) {
                Log.w(TAG, "No description", e)
            }
        }
    }

    private companion object {
        const val TAG = "VigilAi"
        const val MIN_GAP_MS = 15_000L
    }
}
