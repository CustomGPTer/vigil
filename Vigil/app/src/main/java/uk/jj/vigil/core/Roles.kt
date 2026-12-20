// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** What a viewer phone is allowed to do. */
@Serializable
enum class PhoneRole(val label: String) {
    /** Everything: watch, talk, arm, deterrents, settings, delete. */
    FULL("Full control"),
    /** Watch, listen and play recordings. Nothing that changes a camera or removes a recording. */
    VIEW("View only"),
}

/** One viewer phone signed in to the household's Google account. Kept as a small file in Drive. */
@Serializable
data class PhoneEntry(
    val id: String,
    val name: String,
    val role: PhoneRole = PhoneRole.VIEW,
    val addedMs: Long = 0,
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun encode(entry: PhoneEntry): String = json.encodeToString(entry)
        fun decode(text: String): PhoneEntry? = runCatching { json.decodeFromString<PhoneEntry>(text) }.getOrNull()
    }
}

/**
 * The rules for roles. Pure Kotlin, unit tested.
 *
 * Everyone in a household signs in to the same Google account, so roles are guard rails kept by the
 * app itself (a child's or a relative's phone cannot disarm or delete by accident), not a lock
 * against someone who knows the account's password.
 */
object Roles {
    /** The first phone to join is in charge; later ones start as view only until someone promotes them. */
    fun roleForNewPhone(existing: List<PhoneEntry>): PhoneRole =
        if (existing.none { it.role == PhoneRole.FULL }) PhoneRole.FULL else PhoneRole.VIEW

    /**
     * The role a camera gives to the sender of an instruction.
     * No sender means the web viewer, which is only reachable with the account's password: full control.
     * A sender the camera has never heard of is treated as view only.
     */
    fun roleOf(sender: String?, phones: List<PhoneEntry>): PhoneRole {
        if (sender == null) return PhoneRole.FULL
        return phones.firstOrNull { it.id == sender }?.role ?: PhoneRole.VIEW
    }

    /** Whether a phone with [role] may send this kind of instruction to a camera. */
    fun allows(role: PhoneRole, messageType: String): Boolean = when (messageType) {
        LiveMessage.PING, LiveMessage.STATE -> true
        else -> role == PhoneRole.FULL
    }

    /** A role change is refused if it would leave nobody in charge. */
    fun canChange(phones: List<PhoneEntry>, id: String, to: PhoneRole): Boolean {
        if (to == PhoneRole.FULL) return true
        return phones.any { it.id != id && it.role == PhoneRole.FULL }
    }
}
