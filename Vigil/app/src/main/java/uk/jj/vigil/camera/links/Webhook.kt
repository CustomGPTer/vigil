// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.links

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uk.jj.vigil.core.Alert
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Tells a web address of the user's choosing that something happened (for home automation and the
 * like). Off unless the user enters an address. Only a short notice is sent, never a picture.
 */
object Webhook {

    /** The notice, as JSON. Pure, unit tested. */
    fun body(alert: Alert, appVersion: String): String = buildJsonObject {
        put("app", "Vigil")
        put("version", appVersion)
        put("event", alert.headline.name.lowercase())
        put("title", "${alert.headline.label} · ${alert.cameraName}")
        putJsonArray("types") { alert.types.sortedBy { it.ordinal }.forEach { add(JsonPrimitive(it.name.lowercase())) } }
        put("camera", alert.cameraName)
        put("cameraId", alert.cameraId)
        put("critical", alert.critical)
        put("time", Instant.ofEpochMilli(alert.atMs).toString())
        put("id", alert.id)
    }.toString()

    /**
     * Proof that the notice came from this camera: HMAC-SHA256 of the body with the shared secret,
     * sent in the `X-Vigil-Signature` header as `sha256=<hex>`.
     */
    fun signature(secret: String, body: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return "sha256=" + mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /** Only ordinary web addresses are accepted. */
    fun isValidUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!(trimmed.startsWith("https://") || trimmed.startsWith("http://"))) return false
        return runCatching { java.net.URI(trimmed).host?.isNotEmpty() == true }.getOrDefault(false)
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    /**
     * Sends the notice, trying up to three times. Returns null on success or a short reason on failure.
     */
    suspend fun send(url: String, secret: String, body: String, appVersion: String): String? = withContext(Dispatchers.IO) {
        if (!isValidUrl(url)) return@withContext "That is not a web address"
        var problem: String? = null
        repeat(3) { attempt ->
            if (attempt > 0) delay(1_500L * attempt)
            try {
                val request = Request.Builder().url(url.trim())
                    .header("User-Agent", "Vigil/$appVersion")
                    .apply { if (secret.isNotEmpty()) header("X-Vigil-Signature", signature(secret, body)) }
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                http.newCall(request).execute().use { response ->
                    if (response.isSuccessful) return@withContext null
                    problem = "The address answered ${response.code}"
                    // A refusal will not change by asking again.
                    if (response.code in 400..499 && response.code != 429) return@withContext problem
                }
            } catch (e: Exception) {
                problem = "The address could not be reached"
            }
        }
        problem
    }
}
