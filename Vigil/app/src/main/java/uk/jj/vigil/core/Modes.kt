// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

/** What changes with what a camera is for: the one-line description and the ready-made phrases. */
object Modes {

    /** Shown under the choice so the user knows what picking it will do. */
    fun summary(placement: Placement): String = when (placement) {
        Placement.INDOOR -> "People, pets, movement and the usual household sounds. Sound is recorded."
        Placement.OUTDOOR -> "People, vehicles and animals. Sound is not recorded, and a covered lens raises an alert."
        Placement.BABY -> "Crying wakes your phone even on silent. No alerts for wriggling, and the torch never comes on."
        Placement.PET -> "Tells you about your pet, barking and any person. Ordinary movement is recorded quietly."
        Placement.VEHICLE -> "Someone staying near the vehicle for 30 seconds, breaking glass and the camera being knocked."
        Placement.SITE -> "People and vehicles around a cabin or compound. Sound is not recorded."
    }

    /** Quick things to say through the camera, most useful first for this kind of camera. */
    fun phrases(placement: Placement): List<String> = when (placement) {
        Placement.BABY -> listOf(
            "Shh. It's all right. I'm coming.",
            "Go back to sleep, sweetheart.",
            "I'm on my way up.",
            "Night night.",
        )
        Placement.PET -> listOf(
            "Good dog.",
            "Get down.",
            "Off the sofa.",
            "Quiet.",
            "Leave it.",
            "I'll be home soon.",
        )
        Placement.VEHICLE, Placement.SITE -> listOf(
            "You are being recorded.",
            "Please step away from the vehicle.",
            "This area is private. Please leave.",
            "The owner has been alerted.",
        )
        Placement.INDOOR, Placement.OUTDOOR -> listOf(
            "Hello. Can I help you?",
            "Please leave it by the door. Thank you.",
            "I will be with you in a moment.",
            "You are being recorded.",
            "Please step away from the property.",
        )
    }

    /**
     * The event types as one short private label on a Drive file. Drive limits a label to 124 bytes
     * including its name, so the most important types are kept and the rest dropped.
     */
    fun typesLabel(types: Set<EventType>, maxLength: Int = 100): String {
        val out = StringBuilder()
        for (type in EventType.entries) {
            if (type !in types) continue
            val extra = (if (out.isEmpty()) 0 else 1) + type.name.length
            if (out.length + extra > maxLength) break
            if (out.isNotEmpty()) out.append(',')
            out.append(type.name)
        }
        return out.toString()
    }

    fun typesFromLabel(label: String?): Set<EventType> =
        label.orEmpty().split(',').mapNotNullTo(LinkedHashSet()) { name -> EventType.entries.firstOrNull { it.name == name } }
}
