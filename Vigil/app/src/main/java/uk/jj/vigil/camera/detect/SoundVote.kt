// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.detect

import uk.jj.vigil.core.EventType

/**
 * Turns raw sound-classifier labels into Vigil sound events.
 *
 * The classifier is asked about one second of audio at a time. Short, sharp sounds (glass) count on
 * a single window; sustained sounds (alarms, crying, barking, shouting) must be heard in two windows
 * out of the last three so a single cough or door slam does not raise an alert.
 *
 * Pure Kotlin, unit tested.
 */
class SoundVote(private val threshold: Float = 0.30f) {

    private val history = ArrayDeque<Set<EventType>>()

    /**
     * @param scores classifier label → confidence 0..1 for one window of audio
     * @param enabled the sound types the user has ticked
     * @return the sound events confirmed by this window
     */
    fun onWindow(scores: Map<String, Float>, enabled: Set<EventType>): Set<EventType> {
        val heard = HashSet<EventType>()
        for ((label, score) in scores) {
            val type = classify(label) ?: continue
            if (type !in enabled) continue
            val needed = if (type == EventType.GLASS_BREAK) threshold else threshold * minScoreFactor(type)
            if (score >= needed) heard += type
        }
        history.addLast(heard)
        while (history.size > 3) history.removeFirst()

        val confirmed = HashSet<EventType>()
        for (type in heard) {
            if (type == EventType.GLASS_BREAK) {
                confirmed += type
            } else if (history.count { type in it } >= 2) {
                confirmed += type
            }
        }
        return confirmed
    }

    fun reset() = history.clear()

    private fun minScoreFactor(type: EventType): Float = when (type) {
        // Alarms are loud, continuous and unmistakable; ask for a little more confidence.
        EventType.SMOKE_ALARM -> 1.2f
        else -> 1.0f
    }

    companion object {
        /** Maps a classifier label to a Vigil sound type, or null when it is not one we report. */
        fun classify(label: String): EventType? {
            val l = label.lowercase()
            return when {
                "smoke detector" in l || "smoke alarm" in l || "fire alarm" in l || "carbon monoxide" in l ->
                    EventType.SMOKE_ALARM
                "shatter" in l -> EventType.GLASS_BREAK
                "baby cry" in l || "infant cry" in l -> EventType.BABY_CRY
                "bark" in l || "bow-wow" in l || "yip" in l -> EventType.DOG_BARK
                "shout" in l || "yell" in l || "screaming" in l -> EventType.SHOUT
                else -> null
            }
        }
    }
}
