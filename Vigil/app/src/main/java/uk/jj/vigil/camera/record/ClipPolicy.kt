// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.record

import uk.jj.vigil.core.EventType

/**
 * Decides when an event clip starts and stops. No Android types, so the rules are unit tested.
 *
 * Rules (decision 12): a clip starts on the first detection, carries on while detections keep
 * arriving and stops [quietMs] after the last one. One file never grows past the size the user chose
 * (200 MB unless changed): when a clip reaches [maxBytes] (or [maxMs], which only matters for
 * low-quality footage) while activity
 * is still going on, the recorder cuts it on the next key frame and carries on in a new file, so
 * nothing is lost and the finished part can be on its way to Drive.
 */
class ClipPolicy(
    private val quietMs: Long = 6_000,
    private val maxMs: Long = DEFAULT_MAX_MS,
    maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    /** The point at which a file is cut. Can be changed while recording; the file in progress obeys the new value. */
    @Volatile
    var maxBytes: Long = maxBytes

    sealed interface Action {
        data object None : Action
        data object Start : Action
        data class Stop(val types: Set<EventType>, val startMs: Long, val endMs: Long) : Action
    }

    private var recording = false
    private var startMs = 0L
    private var lastActivityMs = 0L
    private val types = LinkedHashSet<EventType>()

    val isRecording: Boolean get() = recording
    val currentTypes: Set<EventType> get() = types

    /** Call when something has been detected. */
    fun onDetection(found: Set<EventType>, nowMs: Long): Action {
        if (found.isEmpty()) return Action.None
        lastActivityMs = nowMs
        if (recording) {
            types += found
            return Action.None
        }
        recording = true
        startMs = nowMs
        types.clear()
        types += found
        return Action.Start
    }

    /**
     * Call regularly (every video frame is fine). [bytes] is how much of the current file has been written.
     * Stops the clip once things have gone quiet. It also stops a clip that has run well past its limit
     * without being cut, which can only happen if key frames stop arriving.
     */
    fun onTick(nowMs: Long, bytes: Long = 0): Action {
        if (!recording) return Action.None
        val quiet = nowMs - lastActivityMs >= quietMs
        val overrun = nowMs - startMs >= maxMs + OVERRUN_MS || bytes >= maxBytes + maxBytes / 20
        if (!quiet && !overrun) return Action.None
        return finish(nowMs)
    }

    /** True when the file in progress has reached its limit and should be cut at the next key frame. */
    fun shouldSplit(nowMs: Long, bytes: Long): Boolean =
        recording && (bytes >= maxBytes || nowMs - startMs >= maxMs)

    /**
     * Ends the file in progress and begins the next at the same instant. Recording carries on, and what
     * has been seen so far is kept for the new file's label.
     */
    fun split(nowMs: Long): Action.Stop {
        val result = Action.Stop(types.toSet(), startMs, nowMs)
        startMs = nowMs
        return result
    }

    /** Close any clip in progress, for example when the camera is stopped or disarmed. */
    fun forceStop(nowMs: Long): Action = if (recording) finish(nowMs) else Action.None

    private fun finish(nowMs: Long): Action {
        recording = false
        val result = Action.Stop(types.toSet(), startMs, nowMs)
        types.clear()
        return result
    }

    companion object {
        /** A little under 200 MB, leaving room for the frames up to the next key frame and the file's own index. */
        const val DEFAULT_MAX_BYTES = 190L * 1024 * 1024

        /** The sizes offered in settings, in MB. */
        val SIZE_CHOICES_MB = listOf(50, 100, 200)
        const val DEFAULT_SIZE_MB = 200

        /**
         * Where to cut a file so that it finishes under [limitMb]: five per cent short, which covers the
         * frames up to the next key frame and the file's own index. An unknown value falls back to 200 MB.
         */
        fun cutBytesFor(limitMb: Int): Long {
            val mb = if (limitMb in SIZE_CHOICES_MB) limitMb else DEFAULT_SIZE_MB
            return mb * 1024L * 1024 * 95 / 100
        }
        /** Ten minutes. At full quality the size limit is reached first, after eight or nine minutes. */
        const val DEFAULT_MAX_MS = 10L * 60 * 1000
        private const val OVERRUN_MS = 15_000L
    }
}
