// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.detect

import uk.jj.vigil.core.Tripwire
import kotlin.math.abs

/**
 * Behaviour rules built on top of detection: crossing a line, staying too long, nobody being seen,
 * and steady movement stopping. All pure Kotlin and unit tested.
 */

/** Follows where movement is from frame to frame and reports when its path crosses a tripwire. */
class TripwireTracker(
    private val maxGapMs: Long = 1_500,
    /** A jump bigger than this (as a share of the picture) is a different object, not a crossing. */
    private val maxJump: Float = 0.45f,
) {
    private var lastX = 0f
    private var lastY = 0f
    private var lastMs = 0L
    private var tracking = false

    /**
     * @param x centre of the moving area, 0..1 across the picture
     * @param y centre of the moving area, 0..1 down the picture
     * @return the lines crossed since the last position, in a direction each line cares about
     */
    fun update(x: Float, y: Float, nowMs: Long, lines: List<Tripwire>): List<Tripwire> {
        val continuous = tracking && nowMs - lastMs <= maxGapMs && abs(x - lastX) <= maxJump && abs(y - lastY) <= maxJump
        val crossed = if (continuous && lines.isNotEmpty()) {
            lines.filter { line -> crosses(line, lastX, lastY, x, y) }
        } else emptyList()
        lastX = x
        lastY = y
        lastMs = nowMs
        tracking = true
        return crossed
    }

    fun reset() { tracking = false }

    private fun crosses(line: Tripwire, px: Float, py: Float, qx: Float, qy: Float): Boolean {
        val before = side(line, px, py)
        val after = side(line, qx, qy)
        // Must end up on the other side of the line...
        if (before == 0f || after == 0f || (before > 0) == (after > 0)) return false
        // ...and pass between its two ends, not round them.
        val a = cross(qx - px, qy - py, line.x1 - px, line.y1 - py)
        val b = cross(qx - px, qy - py, line.x2 - px, line.y2 - py)
        if ((a > 0) == (b > 0) && a != 0f && b != 0f) return false
        return when (line.direction) {
            Tripwire.Direction.BOTH -> true
            Tripwire.Direction.A_TO_B -> before < 0 && after > 0
            Tripwire.Direction.B_TO_A -> before > 0 && after < 0
        }
    }

    /** Negative on the line's left-hand side (as drawn, on screen), positive on its right. */
    private fun side(line: Tripwire, x: Float, y: Float): Float =
        cross(line.x2 - line.x1, line.y2 - line.y1, x - line.x1, y - line.y1)

    private fun cross(ax: Float, ay: Float, bx: Float, by: Float): Float = ax * by - ay * bx
}

/** Reports once when a person has stayed in view for longer than allowed. */
class LingerTracker(private val gapMs: Long = 20_000) {
    private var since = 0L
    private var lastSeen = 0L
    private var present = false
    private var fired = false

    /**
     * Call whenever a person is detected.
     * @return true the first time this visit passes [lingerSeconds]
     */
    fun onPerson(nowMs: Long, lingerSeconds: Int): Boolean {
        if (!present || nowMs - lastSeen > gapMs) {
            present = true
            since = nowMs
            fired = false
        }
        lastSeen = nowMs
        if (lingerSeconds <= 0 || fired) return false
        if (nowMs - since >= lingerSeconds * 1000L) {
            fired = true
            return true
        }
        return false
    }

    fun reset() { present = false }
}

/** Reports once when nothing has been seen for a set number of hours. */
class AbsenceTracker(startMs: Long) {
    private var lastActivity = startMs
    private var fired = false

    fun onActivity(nowMs: Long) {
        lastActivity = nowMs
        fired = false
    }

    fun check(nowMs: Long, absentHours: Int): Boolean {
        if (absentHours <= 0 || fired) return false
        if (nowMs - lastActivity >= absentHours * 3_600_000L) {
            fired = true
            return true
        }
        return false
    }
}

/**
 * Reports once when movement that had been going on steadily stops, for example a machine, a pump
 * or a restless sleeper going still. One-off movement is ignored: it must have been steady first.
 */
class StillnessTracker(
    private val bucketMs: Long = 5_000,
    private val lookBackMs: Long = 120_000,
    private val bucketsForSteady: Int = 8,
) {
    private val buckets = ArrayDeque<Long>()
    private var lastMotion = 0L
    private var wasSteady = false
    private var fired = false

    fun onMotion(nowMs: Long) {
        val bucket = nowMs / bucketMs
        if (buckets.lastOrNull() != bucket) buckets.addLast(bucket)
        while (buckets.isNotEmpty() && (bucket - buckets.first()) * bucketMs > lookBackMs) buckets.removeFirst()
        if (buckets.size >= bucketsForSteady) wasSteady = true
        lastMotion = nowMs
        fired = false
    }

    fun check(nowMs: Long, stoppedMinutes: Int): Boolean {
        if (stoppedMinutes <= 0 || fired || !wasSteady) return false
        if (nowMs - lastMotion >= stoppedMinutes * 60_000L) {
            fired = true
            wasSteady = false
            buckets.clear()
            return true
        }
        return false
    }
}
