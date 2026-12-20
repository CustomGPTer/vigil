// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.live

import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uk.jj.vigil.core.LinkLabels
import uk.jj.vigil.core.PhoneEntry
import uk.jj.vigil.core.PhoneRole
import uk.jj.vigil.core.Roles
import uk.jj.vigil.core.Settings
import uk.jj.vigil.drive.DriveAccount

/** The household's viewer phones and their roles, as seen from this phone. */
data class PhoneList(
    val phones: List<PhoneEntry> = emptyList(),
    /** This phone's own entry, once it has joined; null on a camera phone or before joining. */
    val mine: PhoneEntry? = null,
    val loaded: Boolean = false,
)

/**
 * Keeps the list of viewer phones. Each phone has one small file of its own in Drive, so two phones
 * changing things at the same moment never overwrite each other.
 */
class PhoneRegistry(private val account: DriveAccount, private val settings: Settings) {

    private val mutable = MutableStateFlow(PhoneList())
    val list: StateFlow<PhoneList> = mutable.asStateFlow()

    private val lock = Mutex()
    private val fileIds = HashMap<String, String>()
    private val versions = HashMap<String, Pair<Long, PhoneEntry>>()

    /** This phone's role right now. Until the list has loaded, nothing that needs full control is offered. */
    val myRole: PhoneRole? get() = mutable.value.mine?.role

    fun knows(id: String): Boolean = mutable.value.phones.any { it.id == id }

    /** A camera's view of who sent an instruction. */
    fun roleOf(sender: String?): PhoneRole = Roles.roleOf(sender, mutable.value.phones)

    /** Reads the list from Drive. With [join] set (viewer phones), adds this phone if it is not on it yet. */
    suspend fun refresh(join: Boolean) = lock.withLock {
        if (!account.ensureToken()) return@withLock
        val me = settings.deviceId()
        val files = account.call { it.findByProperties(mapOf(LinkLabels.KIND to LinkLabels.KIND_PHONE)) }
        val phones = ArrayList<PhoneEntry>()
        fileIds.clear()
        for (file in files) {
            // Only fetch a phone's file again when it has changed.
            val known = versions[file.id]
            val entry = if (known != null && known.first == file.modifiedMs) known.second else {
                PhoneEntry.decode(String(account.call { it.download(file.id) }))?.also { versions[file.id] = file.modifiedMs to it }
            } ?: continue
            if (fileIds.containsKey(entry.id)) continue
            fileIds[entry.id] = file.id
            phones += entry
        }
        versions.keys.retainAll(files.mapTo(HashSet()) { it.id })

        var mine = phones.firstOrNull { it.id == me }
        if (mine == null && join) {
            mine = PhoneEntry(me, settings.deviceName() ?: defaultName(), Roles.roleForNewPhone(phones), System.currentTimeMillis())
            fileIds[me] = write(null, mine)
            phones += mine
        }
        mutable.value = PhoneList(phones.sortedBy { it.addedMs }, mine, loaded = true)
    }

    /** Changes a phone's role. Returns false if that would leave nobody in charge. */
    suspend fun setRole(id: String, role: PhoneRole): Boolean = change(id) { phones, entry ->
        if (Roles.canChange(phones, id, role)) entry.copy(role = role) else null
    }

    suspend fun rename(id: String, name: String): Boolean {
        val clean = name.trim().take(30)
        if (clean.isEmpty()) return false
        if (id == settings.deviceId()) settings.setDeviceName(clean)
        return change(id) { _, entry -> entry.copy(name = clean) }
    }

    /** Takes a phone off the list. It can join again, as view only, the next time Vigil is opened on it. */
    suspend fun remove(id: String): Boolean = lock.withLock {
        val current = mutable.value
        val entry = current.phones.firstOrNull { it.id == id } ?: return@withLock false
        if (entry.role == PhoneRole.FULL && !Roles.canChange(current.phones, id, PhoneRole.VIEW)) return@withLock false
        val fileId = fileIds[id] ?: return@withLock false
        account.call { it.delete(fileId) }
        fileIds.remove(id)
        mutable.value = current.copy(phones = current.phones - entry, mine = current.mine?.takeIf { it.id != id })
        true
    }

    private suspend fun change(id: String, edit: (List<PhoneEntry>, PhoneEntry) -> PhoneEntry?): Boolean = lock.withLock {
        val current = mutable.value
        val entry = current.phones.firstOrNull { it.id == id } ?: return@withLock false
        val next = edit(current.phones, entry) ?: return@withLock false
        if (next == entry) return@withLock true
        write(fileIds[id], next)
        mutable.value = current.copy(
            phones = current.phones.map { if (it.id == id) next else it },
            mine = if (current.mine?.id == id) next else current.mine,
        )
        true
    }

    private suspend fun write(fileId: String?, entry: PhoneEntry): String {
        val content = PhoneEntry.encode(entry).toByteArray()
        if (fileId != null) {
            account.call { it.updateContent(fileId, "application/json", content) }
            return fileId
        }
        val folder = account.systemFolder()
        return account.call {
            it.createFile(
                "phone-${entry.id}.json", "application/json", folder,
                mapOf(LinkLabels.KIND to LinkLabels.KIND_PHONE, "device" to entry.id), content,
            )
        }
    }

    private fun defaultName(): String {
        val maker = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() }
        val model = Build.MODEL.orEmpty()
        return (if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model").trim().take(30).ifEmpty { "Phone" }
    }
}
