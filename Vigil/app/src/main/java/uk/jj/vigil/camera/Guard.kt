// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera

import uk.jj.vigil.core.EventType
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Rules that look after the camera phone itself: has it been moved, has the lens been covered, and
 * is the phone healthy. Pure Kotlin and unit tested; the sensor and battery readings are fed in by
 * the engine.
 */

/** Notices the phone being picked up, turned or knocked over, from the direction gravity pulls it. */
class MovedDetector(
    private val angleDegrees: Float = 12f,
    private val settleMs: Long = 4_000,
    private val holdMs: Long = 400,
) {
    private var sx = 0f; private var sy = 0f; private var sz = 0f
    private var bx = 0f; private var by = 0f; private var bz = 0f
    private var started = false
    private var startMs = 0L
    private var hasBaseline = false
    private var movedSince = 0L

    /**
     * @param x, y, z accelerometer reading in m/s²
     * @return true once each time the phone is moved away from where it was resting
     */
    fun onSample(x: Float, y: Float, z: Float, nowMs: Long): Boolean {
        if (!started) {
            started = true
            startMs = nowMs
            sx = x; sy = y; sz = z
            return false
        }
        // Smooth out vibration so a lorry passing does not count.
        sx += (x - sx) * 0.2f; sy += (y - sy) * 0.2f; sz += (z - sz) * 0.2f

        if (!hasBaseline) {
            if (nowMs - startMs >= settleMs) setBaseline()
            return false
        }
        val angle = angleBetween(sx, sy, sz, bx, by, bz)
        if (angle > angleDegrees) {
            if (movedSince == 0L) movedSince = nowMs
            if (nowMs - movedSince >= holdMs) {
                // Wherever it comes to rest becomes the new normal, learned once it has settled, so
                // one move is one report however long the phone takes to come to rest.
                hasBaseline = false
                startMs = nowMs
                movedSince = 0
                return true
            }
        } else {
            movedSince = 0
        }
        return false
    }

    private fun setBaseline() {
        bx = sx; by = sy; bz = sz
        hasBaseline = true
        movedSince = 0
    }

    private fun angleBetween(ax: Float, ay: Float, az: Float, bx: Float, by: Float, bz: Float): Float {
        val dot = ax * bx + ay * by + az * bz
        val mags = sqrt(ax * ax + ay * ay + az * az) * sqrt(bx * bx + by * by + bz * bz)
        if (mags < 1e-3f) return 0f
        return Math.toDegrees(acos((dot / mags).coerceIn(-1f, 1f)).toDouble()).toFloat()
    }
}

/**
 * Notices the picture going suddenly and completely dark and flat, as it does when the lens is
 * covered, taped or sprayed. A room light being switched off looks the same to a camera, which is
 * why this alert is off by default indoors.
 */
class CoveredDetector(
    private val darkLuma: Float = 12f,
    private val flatSpread: Float = 6f,
    private val brightLuma: Float = 40f,
    private val holdMs: Long = 4_000,
    private val memoryMs: Long = 10_000,
) {
    private var lastBrightMs = Long.MIN_VALUE / 2
    private var darkSince = 0L
    private var fired = false

    /**
     * @param meanLuma average brightness of the picture, 0..255
     * @param spread how much brightness varies across the picture (standard deviation)
     */
    fun onFrame(meanLuma: Float, spread: Float, nowMs: Long): Boolean {
        if (meanLuma >= brightLuma) {
            lastBrightMs = nowMs
            darkSince = 0
            fired = false
            return false
        }
        val blocked = meanLuma <= darkLuma && spread <= flatSpread
        if (!blocked) {
            darkSince = 0
            return false
        }
        if (darkSince == 0L) darkSince = nowMs
        // Only a sudden change counts: it must have been properly light moments before.
        val sudden = darkSince - lastBrightMs <= memoryMs
        if (!fired && sudden && nowMs - darkSince >= holdMs) {
            fired = true
            return true
        }
        return false
    }
}

data class HealthReading(val charging: Boolean, val batteryPercent: Int, val temperatureC: Float, val freeBytes: Long)

data class HealthVerdict(
    /** New problems to tell the user about. Each is reported once until it clears. */
    val alerts: Set<EventType>,
    /** 0 normal, 1 lower the frame rate, 2 also lower the picture size and stop the rolling recording. */
    val thermalLevel: Int,
)

/** Watches the camera phone's charger, battery, temperature and storage. */
class HealthMonitor(private val unpluggedGraceMs: Long = 30_000) {
    private var wasCharging: Boolean? = null
    private var unpluggedAtMs = 0L
    private var unpluggedTold = false
    private var lowBatteryTold = false
    private var hotTold = false
    private var storageTold = false
    private var level = 0

    fun update(reading: HealthReading, nowMs: Long): HealthVerdict {
        val alerts = HashSet<EventType>()

        // Charger: a brief blip is ignored; staying unplugged is reported once.
        if (reading.charging) {
            unpluggedAtMs = 0
            unpluggedTold = false
        } else {
            if (wasCharging == true) unpluggedAtMs = nowMs
            if (unpluggedAtMs != 0L && !unpluggedTold && nowMs - unpluggedAtMs >= unpluggedGraceMs) {
                unpluggedTold = true
                alerts += EventType.UNPLUGGED
            }
        }
        wasCharging = reading.charging

        if (!reading.charging && reading.batteryPercent in 0..LOW_BATTERY) {
            if (!lowBatteryTold) {
                lowBatteryTold = true
                alerts += EventType.LOW_BATTERY
            }
        } else if (reading.charging || reading.batteryPercent >= LOW_BATTERY_CLEAR) {
            lowBatteryTold = false
        }

        // Temperature steps up quickly and down slowly so the camera does not flap between settings.
        val t = reading.temperatureC
        level = when (level) {
            0 -> if (t >= HOT_2) 2 else if (t >= HOT_1) 1 else 0
            1 -> if (t >= HOT_2) 2 else if (t <= COOL_0) 0 else 1
            else -> if (t <= COOL_1) (if (t <= COOL_0) 0 else 1) else 2
        }
        if (level > 0 && !hotTold) {
            hotTold = true
            alerts += EventType.OVERHEATING
        } else if (level == 0) {
            hotTold = false
        }

        if (reading.freeBytes in 0 until LOW_STORAGE) {
            if (!storageTold) {
                storageTold = true
                alerts += EventType.LOW_STORAGE
            }
        } else if (reading.freeBytes >= LOW_STORAGE_CLEAR) {
            storageTold = false
        }

        return HealthVerdict(alerts, level)
    }

    companion object {
        const val LOW_BATTERY = 20
        const val LOW_BATTERY_CLEAR = 30
        const val HOT_1 = 45f
        const val HOT_2 = 49f
        const val COOL_1 = 46f
        const val COOL_0 = 41f
        const val LOW_STORAGE = 1L * 1024 * 1024 * 1024
        const val LOW_STORAGE_CLEAR = 2L * 1024 * 1024 * 1024
    }
}
