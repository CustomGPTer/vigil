// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.Clip
import uk.jj.vigil.core.ClipCrypto
import uk.jj.vigil.core.DayRecordings
import uk.jj.vigil.core.Recordings
import uk.jj.vigil.core.Settings
import uk.jj.vigil.drive.DriveAccount
import uk.jj.vigil.drive.NeedsPassphraseException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.SecretKey

/**
 * The viewer's window onto recordings in Drive: what was recorded on a day, thumbnails, and the
 * clips themselves, which are downloaded once and kept for a while so replaying is instant.
 * Encrypted recordings are opened here, with the passphrase typed on this phone.
 */
class ClipLibrary(context: Context, private val account: DriveAccount, private val settings: Settings) {

    private val cacheDir = File(context.cacheDir, "recordings")
    private val sharedDir = File(context.cacheDir, "shared")
    private val thumbs = LruCache<String, Bitmap>(80)
    private val fetching = Mutex()
    private val keys = HashMap<String, SecretKey>()

    /** Everything one camera recorded on [day] (yyyy-MM-dd, the camera's own calendar day). */
    suspend fun day(cameraId: String, day: String): DayRecordings {
        val files = account.call { it.findByProperties(mapOf("cameraId" to cameraId, "day" to day)) }
        return Recordings.assemble(day, files)
    }

    suspend fun hasPassphrase(cameraId: String): Boolean = settings.clipPassphrase(cameraId) != null

    /**
     * Whether [passphrase] is the one this camera's recordings were sealed with.
     * @return null when it cannot be told yet (the camera has not shared its check value)
     */
    suspend fun checkPassphrase(config: CameraConfig?, passphrase: String): Boolean? {
        val salt = config?.encSalt?.let { ClipCrypto.unhex(it) }?.takeIf { it.size == ClipCrypto.SALT_BYTES } ?: return null
        if (config.encCheck.isEmpty()) return null
        val key = withContext(Dispatchers.Default) { ClipCrypto.deriveKey(passphrase, salt) }
        return ClipCrypto.keyCheck(key) == config.encCheck
    }

    suspend fun savePassphrase(cameraId: String, passphrase: String) {
        settings.setClipPassphrase(cameraId, passphrase)
        synchronized(keys) { keys.clear() }
    }

    /** The key for a file with this salt. Working it out is slow by design, so each one is kept. */
    private suspend fun keyFor(cameraId: String, salt: ByteArray): SecretKey {
        val passphrase = settings.clipPassphrase(cameraId) ?: throw NeedsPassphraseException()
        val id = cameraId + ":" + ClipCrypto.hex(salt) + ":" + passphrase
        synchronized(keys) { keys[id] }?.let { return it }
        val key = withContext(Dispatchers.Default) { ClipCrypto.deriveKey(passphrase, salt) }
        synchronized(keys) { keys[id] = key }
        return key
    }

    suspend fun thumb(cameraId: String, fileId: String, encrypted: Boolean): Bitmap? {
        thumbs.get(fileId)?.let { return it }
        var bytes = account.call { it.download(fileId) }
        if (encrypted) {
            val salt = ClipCrypto.readSalt(bytes) ?: return null
            val key = keyFor(cameraId, salt)
            bytes = withContext(Dispatchers.Default) {
                ByteArrayOutputStream(bytes.size).also { out -> ClipCrypto.decrypt(ByteArrayInputStream(bytes), out) { key } }.toByteArray()
            }
        }
        val picture = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } ?: return null
        thumbs.put(fileId, picture)
        return picture
    }

    /** The clip on this phone, downloading (and opening) it first if needed. [onProgress] runs from 0 to 1. */
    suspend fun fetch(cameraId: String, fileId: String, encrypted: Boolean, onProgress: (Float) -> Unit): File = fetching.withLock {
        val target = File(cacheDir, "$fileId.mp4")
        if (target.exists() && target.length() > 0) {
            target.setLastModified(System.currentTimeMillis())
            onProgress(1f)
            return target
        }
        // Fail early, before a long download, if this phone has not been given the passphrase.
        if (encrypted && !hasPassphrase(cameraId)) throw NeedsPassphraseException()
        withContext(Dispatchers.IO) {
            cacheDir.mkdirs()
            trim()
        }
        if (!encrypted) {
            account.call { it.downloadTo(fileId, target, onProgress) }
            return target
        }
        val sealed = File(cacheDir, "$fileId.sealed")
        val partial = File(cacheDir, "$fileId.opening")
        try {
            account.call { it.downloadTo(fileId, sealed, onProgress) }
            val head = withContext(Dispatchers.IO) { sealed.inputStream().use { it.readNBytesCompat(ClipCrypto.HEAD_BYTES) } }
            val salt = ClipCrypto.readSalt(head) ?: throw java.io.IOException("Damaged recording")
            val key = keyFor(cameraId, salt)
            withContext(Dispatchers.IO) {
                sealed.inputStream().buffered().use { input ->
                    partial.outputStream().buffered().use { output -> ClipCrypto.decrypt(input, output) { key } }
                }
                if (!partial.renameTo(target)) throw java.io.IOException("Could not save the recording")
            }
        } finally {
            sealed.delete()
            partial.delete()
        }
        target
    }

    private fun java.io.InputStream.readNBytesCompat(count: Int): ByteArray {
        val buffer = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val read = read(buffer, filled, count - filled)
            if (read < 0) break
            filled += read
        }
        return buffer.copyOf(filled)
    }

    /** A copy with a readable name, in the folder other apps are allowed to be handed files from. */
    suspend fun copyForSharing(source: File, name: String): File = withContext(Dispatchers.IO) {
        sharedDir.mkdirs()
        sharedDir.listFiles()?.forEach { it.delete() }
        val safe = name.replace(Regex("[^A-Za-z0-9 ._-]"), "_")
        File(sharedDir, safe).also { source.copyTo(it, overwrite = true) }
    }

    suspend fun setStarred(clip: Clip, starred: Boolean) {
        account.call { it.setStarred(clip.fileId, starred) }
        clip.thumbId?.let { id -> runCatching { account.call { it.setStarred(id, starred) } } }
    }

    suspend fun delete(clip: Clip) {
        account.call { it.delete(clip.fileId) }
        clip.thumbId?.let { id -> runCatching { account.call { it.delete(id) } } }
        withContext(Dispatchers.IO) { File(cacheDir, "${clip.fileId}.mp4").delete() }
    }

    /** Keeps the downloaded clips under the cap, dropping the ones watched longest ago. */
    private fun trim() {
        val files = cacheDir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= CACHE_CAP_BYTES) break
            total -= file.length()
            file.delete()
        }
    }

    private companion object {
        const val CACHE_CAP_BYTES = 800L * 1024 * 1024
    }
}
