// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.drive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * A Drive request failed. [code] is the HTTP status and [reason] is Google's own short word for what
 * went wrong (such as `storageQuotaExceeded`), when it gave one.
 */
class DriveException(val code: Int, message: String, val reason: String? = null) : IOException(message) {
    val unauthorised: Boolean get() = code == 401
    val notFound: Boolean get() = code == 404
    /** Worth trying again later: rate limits and server-side faults. */
    val temporary: Boolean get() = code == 403 || code == 429 || code >= 500
}

data class DriveFile(
    val id: String,
    val name: String,
    val createdTime: String? = null,
    /** Vigil's private labels on the file. */
    val properties: Map<String, String> = emptyMap(),
    /** When the file's contents last changed, by Google's clock; 0 if unknown. */
    val modifiedMs: Long = 0,
    val starred: Boolean = false,
    val sizeBytes: Long = 0,
)

/** The sums behind sending a large file in pieces, kept apart from the network code so they can be unit tested. */
object UploadPlan {
    /** Drive wants every piece but the last to be a multiple of 256 KB. */
    const val PIECE_BYTES = 8L * 1024 * 1024
    const val MAX_FAILURES = 6

    fun contentRange(offset: Long, length: Int, total: Long): String =
        if (total == 0L) "bytes */0" else "bytes $offset-${offset + length - 1}/$total"

    /** Where to carry on from, given the Range header of Drive's "not finished yet" answer, such as `bytes=0-8388607`. */
    fun nextOffset(range: String?): Long = range?.substringAfterLast('-', "")?.trim()?.toLongOrNull()?.plus(1) ?: 0L

    /** How long to wait before trying again: one second, then two, four and so on, up to thirty. */
    fun pauseMs(failures: Int): Long = (1_000L shl (failures - 1).coerceIn(0, 5)).coerceAtMost(30_000L)

    /**
     * Google's short reason from the body of a failed reply, such as `storageQuotaExceeded`, or null if
     * the body does not carry one.
     */
    fun reason(body: String): String? = runCatching {
        val error = Json.parseToJsonElement(body).jsonObject["error"]?.jsonObject ?: return@runCatching null
        error["errors"]?.jsonArray?.firstOrNull()?.jsonObject?.get("reason")?.jsonPrimitive?.content
            ?: error["status"]?.jsonPrimitive?.content
    }.getOrNull()?.takeIf { it.isNotBlank() }?.take(60)
}

/** The handful of Google Drive calls Vigil needs, over plain HTTPS. */
class DriveApi(
    private val token: () -> String,
    /** Where Drive lives. Only ever changed by the unit tests, which stand in a pretend Drive. */
    private val base: String = BASE,
    private val uploadBase: String = UPLOAD,
) {

    // Every small request has an overall time limit, so a connection that goes silent can never leave
    // the app waiting for ever.
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()
    /** For one 8 MB piece of an upload, which can fairly take minutes on a slow connection. */
    private val uploadHttp = http.newBuilder().callTimeout(15, TimeUnit.MINUTES).build()
    /** For whole-file downloads, which have no fair overall limit; a stalled one still ends on the read timeout. */
    private val downloadHttp = http.newBuilder().callTimeout(0, TimeUnit.SECONDS).build()
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Google's clock at the last reply, or 0 before any reply. Comparing this with a file's
     * [DriveFile.modifiedMs] gives the file's age without trusting either phone's own clock.
     */
    @Volatile
    var serverTimeMs: Long = 0
        private set

    /** The signed-in account's email address. */
    suspend fun accountEmail(): String? {
        val body = get("$base/about".toHttpUrl().newBuilder().addQueryParameter("fields", "user(emailAddress)").build().toString())
        return body["user"]?.jsonObject?.get("emailAddress")?.jsonPrimitive?.content
    }

    /**
     * Folders called [name] directly under [parentId] ("root" for the top of My Drive), oldest first.
     * There should only ever be one; asking for them in a fixed order means every phone settles on the
     * same folder even if a second one was once made by mistake.
     */
    suspend fun foldersNamed(name: String, parentId: String): List<DriveFile> {
        val q = "name = '${escape(name)}' and mimeType = '$FOLDER' and '$parentId' in parents and trashed = false"
        val url = "$base/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .addQueryParameter("fields", "files(id,name,createdTime)")
            .addQueryParameter("orderBy", "createdTime")
            .addQueryParameter("pageSize", "20")
            .build().toString()
        return get(url)["files"]?.jsonArray.orEmpty().mapNotNull { element ->
            val o = element.jsonObject
            val id = o["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
            DriveFile(id, o["name"]?.jsonPrimitive?.content.orEmpty(), o["createdTime"]?.jsonPrimitive?.content)
        }
    }

    suspend fun createFolder(name: String, parentId: String): String {
        val metadata = buildJsonObject {
            put("name", name)
            put("mimeType", FOLDER)
            putJsonArray("parents") { add(JsonPrimitive(parentId)) }
        }
        val created = send(
            Request.Builder().url("$base/files?fields=id").post(metadata.toString().toRequestBody(JSON_TYPE)),
        )
        return created["id"]?.jsonPrimitive?.content ?: throw DriveException(500, "Folder was not created")
    }

    /** Finds a folder by name under [parentId] ("root" for the top of My Drive), creating it if needed. */
    suspend fun ensureFolder(name: String, parentId: String): String =
        foldersNamed(name, parentId).firstOrNull()?.id ?: createFolder(name, parentId)

    /**
     * Uploads a file with Drive's resumable protocol.
     * @param properties small private labels stored with the file (only Vigil can read them)
     * @return the new file's id
     */
    suspend fun upload(
        file: File, name: String, mimeType: String, parentId: String, properties: Map<String, String>,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): String {
        // Nothing to send in pieces: an empty file is made in one go.
        if (file.length() == 0L) return createFile(name, mimeType, parentId, properties, ByteArray(0))
        return withContext(Dispatchers.IO) {
            val metadata = buildJsonObject {
                put("name", name)
                putJsonArray("parents") { add(JsonPrimitive(parentId)) }
                put("appProperties", buildJsonObject { properties.forEach { (k, v) -> put(k, v) } })
            }
            val start = Request.Builder()
                .url("$uploadBase/files?uploadType=resumable&fields=id")
                .header("Authorization", "Bearer ${token()}")
                .header("X-Upload-Content-Type", mimeType)
                .header("X-Upload-Content-Length", file.length().toString())
                .post(metadata.toString().toRequestBody(JSON_TYPE))
                .build()
            val session = http.newCall(start).execute().use { response ->
                if (!response.isSuccessful) {
                    val reason = UploadPlan.reason(response.body?.string().orEmpty())
                    throw DriveException(response.code, "Upload could not start (${response.code})", reason)
                }
                response.header("Location") ?: throw DriveException(500, "Upload session missing")
            }
            sendInPieces(session, file, mimeType) { sent, total ->
                ensureActive()
                onProgress(sent, total)
            }
        }
    }

    /**
     * Sends [file] to an upload session a piece at a time. If the connection drops, asks Drive how much
     * arrived and carries on from there, so a long clip is not started again from the beginning.
     */
    private fun sendInPieces(session: String, file: File, mimeType: String, onProgress: (Long, Long) -> Unit): String {
        val total = file.length()
        val type = mimeType.toMediaType()
        var offset = 0L
        var failures = 0
        java.io.RandomAccessFile(file, "r").use { source ->
            while (true) {
                onProgress(offset, total)
                val length = minOf(UploadPlan.PIECE_BYTES, total - offset).toInt()
                val piece = ByteArray(length)
                source.seek(offset)
                source.readFully(piece)
                val request = Request.Builder()
                    .url(session)
                    .header("Content-Range", UploadPlan.contentRange(offset, length, total))
                    .put(piece.toRequestBody(type))
                    .build()
                try {
                    uploadHttp.newCall(request).execute().use { response ->
                        val text = response.body?.string().orEmpty()
                        when {
                            response.isSuccessful ->
                                return json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.content
                                    ?: throw DriveException(500, "Upload returned no file id")
                            response.code == 308 -> {
                                val next = UploadPlan.nextOffset(response.header("Range"))
                                // Drive took none of that piece. Count it as a failed try, or this could go round for ever.
                                if (next <= offset) throw java.io.IOException("Drive did not take the last piece")
                                offset = next
                                failures = 0
                            }
                            response.code in 500..599 || response.code == 429 -> throw java.io.IOException("Drive is busy (${response.code})")
                            else -> throw DriveException(response.code, "Upload failed (${response.code})", UploadPlan.reason(text))
                        }
                    }
                } catch (e: DriveException) {
                    throw e // Drive said no: trying the same piece again will not help.
                } catch (e: java.io.IOException) {
                    if (++failures > UploadPlan.MAX_FAILURES) throw e
                    Thread.sleep(UploadPlan.pauseMs(failures))
                    // Find out how much Drive has, then carry on from there.
                    val ask = Request.Builder()
                        .url(session)
                        .header("Content-Range", "bytes */$total")
                        .put(ByteArray(0).toRequestBody(null))
                        .build()
                    http.newCall(ask).execute().use { response ->
                        val text = response.body?.string().orEmpty()
                        when {
                            response.isSuccessful ->
                                return json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.content
                                    ?: throw DriveException(500, "Upload returned no file id")
                            response.code == 308 -> offset = UploadPlan.nextOffset(response.header("Range"))
                            // The session itself has gone: give up on this attempt and let the next pass start a new one.
                            else -> throw DriveException(response.code, "Upload was interrupted (${response.code})", UploadPlan.reason(text))
                        }
                    }
                }
            }
        }
    }

    /** This camera's clips and thumbnails created before [beforeIso] that the user has not starred. */
    suspend fun listExpired(cameraId: String, beforeIso: String): List<DriveFile> {
        // Only recordings expire. The camera's standing files carry the same camera id and must stay.
        val q = "trashed = false and starred = false and createdTime < '$beforeIso' " +
            "and appProperties has { key='cameraId' and value='${escape(cameraId)}' } " +
            "and (appProperties has { key='vigil' and value='clip' } or appProperties has { key='vigil' and value='thumb' } " +
            "or appProperties has { key='vigil' and value='timelapse' })"
        return list(q)
    }

    /** Folders directly inside [parentId]. */
    suspend fun listFolders(parentId: String): List<DriveFile> =
        list("'$parentId' in parents and trashed = false and mimeType = '$FOLDER'")

    suspend fun isEmptyFolder(folderId: String): Boolean {
        val url = "$base/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", "'$folderId' in parents and trashed = false")
            .addQueryParameter("fields", "files(id)")
            .addQueryParameter("pageSize", "1")
            .build().toString()
        return get(url)["files"]?.jsonArray.isNullOrEmpty()
    }

    /** Vigil's files that carry every one of these private labels. */
    suspend fun findByProperties(properties: Map<String, String>, modifiedAfterMs: Long = 0): List<DriveFile> {
        var q = properties.entries.joinToString(" and ", prefix = "trashed = false and ") { (k, v) ->
            "appProperties has { key='${escape(k)}' and value='${escape(v)}' }"
        }
        if (modifiedAfterMs > 0) q += " and modifiedTime > '${java.time.Instant.ofEpochMilli(modifiedAfterMs)}'"
        return list(q)
    }

    /** Creates a small file in one request. Use [upload] for anything large. */
    suspend fun createFile(
        name: String, mimeType: String, parentId: String, properties: Map<String, String>, content: ByteArray,
    ): String = withContext(Dispatchers.IO) {
        val metadata = buildJsonObject {
            put("name", name)
            putJsonArray("parents") { add(JsonPrimitive(parentId)) }
            put("appProperties", buildJsonObject { properties.forEach { (k, v) -> put(k, v) } })
        }
        val body = MultipartBody.Builder()
            .setType("multipart/related".toMediaType())
            .addPart(metadata.toString().toRequestBody(JSON_TYPE))
            .addPart(content.toRequestBody(mimeType.toMediaType()))
            .build()
        val request = Request.Builder()
            .url("$uploadBase/files?uploadType=multipart&fields=id")
            .header("Authorization", "Bearer ${token()}")
            .post(body)
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw DriveException(response.code, "Could not create $name (${response.code})")
            json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.content
                ?: throw DriveException(500, "Create returned no file id")
        }
    }

    /** Replaces a file's contents, keeping its id. */
    suspend fun updateContent(fileId: String, mimeType: String, content: ByteArray) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$uploadBase/files/$fileId?uploadType=media")
            .header("Authorization", "Bearer ${token()}")
            .patch(content.toRequestBody(mimeType.toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw DriveException(response.code, "Update failed (${response.code})")
        }
    }

    suspend fun download(fileId: String): ByteArray = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$base/files/$fileId?alt=media")
            .header("Authorization", "Bearer ${token()}")
            .get()
            .build()
        downloadHttp.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw DriveException(response.code, "Download failed (${response.code})")
            response.body?.bytes() ?: ByteArray(0)
        }
    }

    /**
     * Downloads a large file straight to disk, reporting progress from 0 to 1 as it goes.
     * The file appears at [target] only once it is complete.
     */
    suspend fun downloadTo(fileId: String, target: File, onProgress: (Float) -> Unit = {}) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$base/files/$fileId?alt=media")
            .header("Authorization", "Bearer ${token()}")
            .get()
            .build()
        val partial = File(target.parentFile, target.name + ".part")
        try {
            downloadHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw DriveException(response.code, "Download failed (${response.code})")
                val body = response.body ?: throw DriveException(500, "Download was empty")
                val total = body.contentLength()
                var done = 0L
                body.byteStream().use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            done += read
                            if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            if (!partial.renameTo(target)) throw java.io.IOException("Could not save the download")
        } finally {
            partial.delete()
        }
    }

    /** Stars or un-stars a file. Starred recordings are never cleared automatically. */
    suspend fun setStarred(fileId: String, starred: Boolean) {
        val body = buildJsonObject { put("starred", starred) }
        send(Request.Builder().url("$base/files/$fileId?fields=id").patch(body.toString().toRequestBody(JSON_TYPE)))
    }

    private suspend fun list(q: String): List<DriveFile> {
        val out = ArrayList<DriveFile>()
        var page: String? = null
        do {
            val builder = "$base/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", q)
                .addQueryParameter("fields", "nextPageToken,files(id,name,createdTime,modifiedTime,appProperties,starred,size)")
                .addQueryParameter("pageSize", "200")
            if (page != null) builder.addQueryParameter("pageToken", page)
            val body = get(builder.build().toString())
            body["files"]?.jsonArray?.forEach { element ->
                val o = element.jsonObject
                val id = o["id"]?.jsonPrimitive?.content ?: return@forEach
                val props = o["appProperties"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
                val modified = o["modifiedTime"]?.jsonPrimitive?.content
                    ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
                out += DriveFile(
                    id, o["name"]?.jsonPrimitive?.content.orEmpty(), o["createdTime"]?.jsonPrimitive?.content, props, modified,
                    starred = o["starred"]?.jsonPrimitive?.content == "true",
                    sizeBytes = o["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                )
            }
            page = body["nextPageToken"]?.jsonPrimitive?.content
        } while (page != null)
        return out
    }

    suspend fun delete(fileId: String) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("$base/files/$fileId").header("Authorization", "Bearer ${token()}").delete().build()
        http.newCall(request).execute().use { response ->
            // Already gone is as good as deleted.
            if (!response.isSuccessful && response.code != 404) throw DriveException(response.code, "Delete failed (${response.code})")
        }
    }

    private suspend fun get(url: String): JsonObject = send(Request.Builder().url(url).get())

    private suspend fun send(builder: Request.Builder): JsonObject = withContext(Dispatchers.IO) {
        val request = builder.header("Authorization", "Bearer ${token()}").build()
        http.newCall(request).execute().use { response ->
            response.headers.getDate("Date")?.let { serverTimeMs = it.time }
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw DriveException(response.code, "Drive request failed (${response.code})", UploadPlan.reason(text))
            if (text.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(text).jsonObject
        }
    }

    private fun escape(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")

    private companion object {
        const val BASE = "https://www.googleapis.com/drive/v3"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
        const val FOLDER = "application/vnd.google-apps.folder"
        val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
