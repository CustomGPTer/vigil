// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

/** The weekly timetable. Pure rules, unit tested. */
object ArmSchedule {
    const val MINUTES_PER_DAY = 24 * 60

    /**
     * @param dayOfWeek 1 (Monday) to 7 (Sunday)
     * @param minuteOfDay 0 to 1439
     */
    fun isInside(windows: List<ArmWindow>, dayOfWeek: Int, minuteOfDay: Int): Boolean {
        val yesterday = if (dayOfWeek == 1) 7 else dayOfWeek - 1
        return windows.any { w ->
            val start = w.startMinute.coerceIn(0, MINUTES_PER_DAY - 1)
            val end = w.endMinute.coerceIn(0, MINUTES_PER_DAY)
            when {
                // An ordinary period inside one day.
                end > start -> dayOfWeek in w.days && minuteOfDay in start until end
                // Runs past midnight: the evening part belongs to the ticked day, the morning part to the day after.
                else -> (dayOfWeek in w.days && minuteOfDay >= start) || (yesterday in w.days && minuteOfDay < end)
            }
        }
    }
}

/**
 * Decides whether a camera is armed right now.
 *
 * With no automatic arming switched on, the manual switch is the answer. With a timetable, or
 * arm-when-away, the camera arms whenever any of those says so; flicking the manual switch then
 * overrides the automatic answer only until the automatic answer next changes, so a forgotten
 * override cannot leave a camera disarmed for days.
 */
class ArmingPolicy {
    private var override: Boolean? = null
    private var overrideMadeWhenAutoWas: Boolean? = null

    /** What the automatic rules say, or null when none are switched on (or they cannot tell yet). */
    fun automatic(config: CameraConfig, dayOfWeek: Int, minuteOfDay: Int, ownerHome: Boolean?): Boolean? {
        val verdicts = ArrayList<Boolean>(2)
        if (config.scheduleEnabled) verdicts += ArmSchedule.isInside(config.schedule, dayOfWeek, minuteOfDay)
        if (config.armWhenAway && ownerHome != null) verdicts += !ownerHome
        return if (verdicts.isEmpty()) null else verdicts.any { it }
    }

    /** The user flicked the manual switch. */
    fun manual(armed: Boolean, automaticNow: Boolean?) {
        override = armed
        overrideMadeWhenAutoWas = automaticNow
    }

    fun isArmed(config: CameraConfig, dayOfWeek: Int, minuteOfDay: Int, ownerHome: Boolean?): Boolean {
        val auto = automatic(config, dayOfWeek, minuteOfDay, ownerHome) ?: run {
            override = null
            return config.armed
        }
        val manual = override
        if (manual != null) {
            if (overrideMadeWhenAutoWas == auto) return manual
            override = null
        }
        return auto
    }
}
