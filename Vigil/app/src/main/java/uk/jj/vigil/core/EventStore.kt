// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The camera phone's record of events. One small JSON file, rewritten atomically, so a crash or
 * power cut can never leave a half-written index behind.
 */
class EventStore(private val dir: File) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val indexFile = File(dir, "events.json")
    private val lock = Any()
    private val state = MutableStateFlow<List<EventRecord>>(emptyList())

    /** Newest first. */
    val events: StateFlow<List<EventRecord>> = state.asStateFlow()

    init {
        dir.mkdirs()
        state.value = load()
    }

    fun clipFile(name: String): File = File(dir, name)

    fun add(record: EventRecord) = mutate { it + record }

    fun update(id: String, change: (EventRecord) -> EventRecord) =
        mutate { list -> list.map { if (it.id == id) change(it) else it } }

    /** Removes the records and deletes their local files. */
    fun remove(ids: Set<String>) {
        if (ids.isEmpty()) return
        val gone = state.value.filter { it.id in ids }
        mutate { list -> list.filterNot { it.id in ids } }
        gone.forEach { deleteLocalFiles(it) }
    }

    fun deleteLocalFiles(record: EventRecord) {
        File(dir, record.clipFile).delete()
        record.thumbFile?.let { File(dir, it).delete() }
    }

    fun pendingUpload(): List<EventRecord> = state.value.filter { !it.uploaded }.sortedBy { it.startMs }

    private fun mutate(change: (List<EventRecord>) -> List<EventRecord>) {
        synchronized(lock) {
            val next = change(state.value).sortedByDescending { it.startMs }
            save(next)
            state.value = next
        }
    }

    private fun load(): List<EventRecord> {
        if (!indexFile.exists()) return emptyList()
        return runCatching { json.decodeFromString<List<EventRecord>>(indexFile.readText()) }
            .getOrElse {
                // Keep the damaged file for inspection instead of silently losing it.
                indexFile.renameTo(File(dir, "events.damaged.${System.currentTimeMillis()}.json"))
                emptyList()
            }
            .sortedByDescending { it.startMs }
    }

    private fun save(list: List<EventRecord>) {
        val tmp = File(dir, "events.json.tmp")
        tmp.writeText(json.encodeToString(list))
        if (!tmp.renameTo(indexFile)) {
            indexFile.delete()
            tmp.renameTo(indexFile)
        }
    }
}
