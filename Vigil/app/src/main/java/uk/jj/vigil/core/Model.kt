// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import kotlinx.serialization.Serializable

/** What this phone is being used as. Chosen on first run, changeable in Settings. */
@Serializable
enum class Role { NONE, CAMERA, VIEWER }

/** Where a camera is placed. Drives sensible defaults (for example, audio off outdoors). */
@Serializable
enum class Placement(val label: String, val audioByDefault: Boolean) {
    INDOOR("Inside the home", true),
    OUTDOOR("Outside the home", false),
    BABY("Baby monitor", true),
    PET("Pet cam", true),
    VEHICLE("Vehicle guard", false),
    SITE("Site cabin or compound", false),
}

/** Everything Vigil can report. Order is the priority used when one label must be shown. */
@Serializable
enum class EventType(val label: String, val group: Group, val isSound: Boolean = false) {
    SMOKE_ALARM("Smoke or CO alarm", Group.DETECTION, isSound = true),
    GLASS_BREAK("Glass breaking", Group.DETECTION, isSound = true),
    TAMPER_MOVED("Camera moved", Group.TAMPER),
    TAMPER_COVERED("Lens covered", Group.TAMPER),
    PERSON("Person", Group.DETECTION),
    LINGER("Person lingering", Group.BEHAVIOUR),
    LINE_CROSSED("Line crossed", Group.BEHAVIOUR),
    BABY_CRY("Baby crying", Group.DETECTION, isSound = true),
    SHOUT("Shouting", Group.DETECTION, isSound = true),
    VEHICLE("Vehicle", Group.DETECTION),
    PET("Pet", Group.DETECTION),
    DOG_BARK("Dog barking", Group.DETECTION, isSound = true),
    MOTION_STOPPED("Movement stopped", Group.BEHAVIOUR),
    ABSENT("Nobody seen", Group.BEHAVIOUR),
    CAMERA_OFFLINE("Camera offline", Group.TAMPER),
    OVERHEATING("Phone overheating", Group.HEALTH),
    UNPLUGGED("Charger unplugged", Group.HEALTH),
    LOW_BATTERY("Battery low", Group.HEALTH),
    LOW_STORAGE("Storage nearly full", Group.HEALTH),
    MOTION("Movement", Group.DETECTION),
    ;

    enum class Group { DETECTION, BEHAVIOUR, TAMPER, HEALTH }

    companion object {
        val defaultSounds: Set<EventType> = setOf(SMOKE_ALARM, GLASS_BREAK, BABY_CRY, DOG_BARK, SHOUT)

        /** Alerts that sound even when the viewer phone is on silent, unless the user changes them. */
        val defaultCritical: Set<EventType> = setOf(SMOKE_ALARM, GLASS_BREAK, TAMPER_MOVED, TAMPER_COVERED)

        /** The single most important label in a set, for titles and thumbnails. */
        fun headline(types: Set<EventType>): EventType = entries.firstOrNull { it in types } ?: MOTION
    }
}

/** A rectangle in picture-relative units, 0..1 on both axes, origin top-left. */
@Serializable
data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun normalised(): NormRect = NormRect(
        minOf(left, right).coerceIn(0f, 1f),
        minOf(top, bottom).coerceIn(0f, 1f),
        maxOf(left, right).coerceIn(0f, 1f),
        maxOf(top, bottom).coerceIn(0f, 1f),
    )

    fun intersects(o: NormRect): Boolean =
        left < o.right && o.left < right && top < o.bottom && o.top < bottom

    val isEmpty: Boolean get() = right <= left || bottom <= top
}

/** An area of the picture the user has drawn, either the only place to watch or a place to ignore. */
@Serializable
data class Zone(val id: String, val name: String = "", val rect: NormRect, val mode: Mode = Mode.WATCH) {
    @Serializable
    enum class Mode { WATCH, IGNORE }
}

/**
 * A tripwire drawn from (x1, y1) to (x2, y2) in picture-relative units. "A to B" means crossing from
 * the left-hand side of the line to its right-hand side, looking along the line as it was drawn.
 */
@Serializable
data class Tripwire(
    val id: String,
    val name: String = "",
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val direction: Direction = Direction.BOTH,
) {
    @Serializable
    enum class Direction { BOTH, A_TO_B, B_TO_A }
}

/** A weekly arming period. Days are 1 (Monday) to 7 (Sunday). An end at or before the start runs past midnight. */
@Serializable
data class ArmWindow(val days: Set<Int>, val startMinute: Int, val endMinute: Int)

@Serializable
enum class DeterrentAction(val label: String) {
    VOICE("Spoken warning"),
    TORCH("Flashing torch"),
    SIREN("Siren"),
}

/** Per-camera settings. Stored as JSON on the camera phone and mirrored to Drive for viewers. */
@Serializable
data class CameraConfig(
    val id: String,
    val name: String = "Camera",
    val placement: Placement = Placement.INDOOR,
    /** The manual arm switch. Automatic arming, when switched on, can override it. */
    val armed: Boolean = true,
    /** 1 (least sensitive) to 100 (most sensitive). */
    val sensitivity: Int = 55,
    /** When true any movement makes a clip; when false only the ticked object types do. */
    val anyMovement: Boolean = true,
    val detectPerson: Boolean = true,
    val detectPet: Boolean = true,
    val detectVehicle: Boolean = true,
    val sounds: Set<EventType> = EventType.defaultSounds,
    val audioInClips: Boolean = Placement.INDOOR.audioByDefault,
    val useFrontLens: Boolean = false,
    val lowLightBoost: Boolean = true,
    val torchOnDetection: Boolean = false,
    /** Slow-shutter night mode: longer exposures in the dark, at the cost of smoothness. */
    val nightMode: Boolean = false,
    val timestampOverlay: Boolean = true,
    val retentionDays: Int = 30,
    /** Space for the non-stop recording kept on the camera phone, in GB. 0 switches it off. */
    val rollingStorageGb: Int = 16,
    /** The largest one clip file may be, in MB: 50, 100 or 200. A longer event carries on in a new file. */
    val maxClipMb: Int = 200,
    /** Hold clips and time-lapse films on the phone until it is on Wi-Fi, to spare mobile data. */
    val uploadWifiOnly: Boolean = false,
    /** One picture a minute, made into a short film of each day. */
    val timelapse: Boolean = true,
    /** Areas that are blacked out and never recorded. Empty unless the user draws some. */
    val masks: List<NormRect> = emptyList(),

    // Zones, tripwires and behaviour
    val zones: List<Zone> = emptyList(),
    val tripwires: List<Tripwire> = emptyList(),
    /** Alert when a person stays in view this long. 0 is off. */
    val lingerSeconds: Int = 0,
    /** Alert when nobody has been seen for this long. 0 is off. */
    val absentHours: Int = 0,
    /** Alert when steady movement stops for this long. 0 is off. */
    val stoppedMinutes: Int = 0,

    // Arming
    val scheduleEnabled: Boolean = false,
    val schedule: List<ArmWindow> = emptyList(),
    /** Arm when the owner's phone leaves home and disarm when it returns. */
    val armWhenAway: Boolean = false,

    // Alerts
    /** Types the viewer is told about. Everything else is still recorded. */
    val alertTypes: Set<EventType> = EventType.entries.toSet(),
    /** Types that sound even when the viewer phone is on silent. */
    val criticalTypes: Set<EventType> = EventType.defaultCritical,

    // Deterrents
    val autoDeterrent: Boolean = false,
    val autoDeterrentTypes: Set<EventType> = setOf(EventType.PERSON),
    val autoDeterrentAction: DeterrentAction = DeterrentAction.VOICE,
    val autoDeterrentNightOnly: Boolean = true,
    val warningText: String = "You are being recorded. Please leave.",

    // Tamper and phone health
    val tamperMoved: Boolean = true,
    /** Off by default indoors, where lights are switched off every night. */
    val tamperCovered: Boolean = false,
    val healthAlerts: Boolean = true,

    // Privacy
    /** Stop recording altogether while someone is at home. Live view on request still works. */
    val pauseWhenHome: Boolean = false,
    /**
     * Recordings are encrypted on the camera phone before upload. The passphrase itself is typed on
     * each phone and never stored here; [encSalt] and [encCheck] only let another phone confirm that
     * the passphrase typed there is the right one.
     */
    val encryptClips: Boolean = false,
    val encSalt: String = "",
    val encCheck: String = "",
    /** Spoken warnings play the user's own recording instead of the phone's built-in voice. */
    val ownVoice: Boolean = false,
) {
    fun wantsObjects(): Boolean = detectPerson || detectPet || detectVehicle

    fun objectEnabled(type: EventType): Boolean = when (type) {
        EventType.PERSON -> detectPerson
        EventType.PET -> detectPet
        EventType.VEHICLE -> detectVehicle
        else -> false
    }

    /**
     * Sensible defaults for what the camera is for, applied when the user picks one. Nothing the user
     * drew (zones, masks, tripwires), named or scheduled is touched, and everything set here can be
     * changed afterwards.
     */
    fun withPlacement(next: Placement): CameraConfig {
        val base = copy(
            placement = next,
            audioInClips = next.audioByDefault,
            tamperCovered = next == Placement.OUTDOOR || next == Placement.SITE || next == Placement.VEHICLE,
            sounds = EventType.defaultSounds,
            anyMovement = true,
            detectPerson = true,
            detectPet = true,
            detectVehicle = true,
            lingerSeconds = 0,
            torchOnDetection = false,
            alertTypes = EventType.entries.toSet(),
            criticalTypes = EventType.defaultCritical,
        )
        return when (next) {
            // Baby monitor: crying is what matters. Never light the room, never nag about a baby wriggling.
            Placement.BABY -> base.copy(
                sounds = setOf(EventType.BABY_CRY, EventType.SMOKE_ALARM),
                detectPet = false,
                detectVehicle = false,
                lowLightBoost = true,
                alertTypes = base.alertTypes - EventType.MOTION - EventType.PERSON - EventType.MOTION_STOPPED,
                criticalTypes = base.criticalTypes + EventType.BABY_CRY,
                autoDeterrent = false,
            )
            // Pet cam: what the animal is up to, and barking. People still count, in case of a break-in.
            Placement.PET -> base.copy(
                sounds = setOf(EventType.DOG_BARK, EventType.SMOKE_ALARM, EventType.GLASS_BREAK),
                detectVehicle = false,
                alertTypes = base.alertTypes - EventType.MOTION,
                autoDeterrent = false,
            )
            // Vehicle and parking guard: someone hanging about the car, glass, and the camera being knocked.
            Placement.VEHICLE -> base.copy(
                sounds = setOf(EventType.GLASS_BREAK),
                detectPet = false,
                lingerSeconds = 30,
                torchOnDetection = true,
                tamperMoved = true,
                alertTypes = base.alertTypes - EventType.MOTION - EventType.PET,
                criticalTypes = base.criticalTypes + EventType.LINGER,
            )
            else -> base
        }
    }
}

/** One recorded event. The clip and thumbnail live in the camera phone's event folder until uploaded. */
@Serializable
data class EventRecord(
    val id: String,
    val cameraId: String,
    val startMs: Long,
    val endMs: Long,
    val types: Set<EventType>,
    val clipFile: String,
    val thumbFile: String? = null,
    val sizeBytes: Long = 0,
    val driveFileId: String? = null,
    val driveThumbId: String? = null,
    val starred: Boolean = false,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0)
    val uploaded: Boolean get() = driveFileId != null
}
