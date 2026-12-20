// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.ai

import android.util.Base64
import kotlinx.coroutines.Dispatchers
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
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uk.jj.vigil.core.AiOptions
import uk.jj.vigil.core.AiProvider
import java.util.concurrent.TimeUnit

/** A request to an AI service, ready to send. Kept as plain data so its shape can be unit tested. */
data class AiRequest(val url: String, val headers: Map<String, String>, val body: String?)

/** The service refused, or could not be reached. [message] is fit to show the user. */
class AiException(message: String) : Exception(message)

/**
 * The optional AI helper: sends one still picture from an event to an AI service the user has chosen,
 * with the user's own key, and gets back a one-line description for the alert. Off by default.
 */
object AiHelper {
    const val PROMPT = "This is a still from a home security camera. In one short plain sentence of at most 15 words, " +
        "say what is happening. Describe only what is visible. Do not guess who anyone is. No preamble."

    private val json = Json { ignoreUnknownKeys = true }

    private fun base(options: AiOptions): String =
        options.baseUrl.trim().ifEmpty { options.provider.defaultBase }.trimEnd('/')

    // ------------------------------------------------------------------ building requests (pure)

    fun describeRequest(options: AiOptions, jpegBase64: String): AiRequest = when (options.provider) {
        AiProvider.OPENAI, AiProvider.CUSTOM -> AiRequest(
            url = base(options) + "/chat/completions",
            headers = mapOf("Authorization" to "Bearer ${options.key.trim()}"),
            body = buildJsonObject {
                put("model", options.model.trim())
                putJsonArray("messages") {
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            add(buildJsonObject { put("type", "text"); put("text", PROMPT) })
                            add(buildJsonObject {
                                put("type", "image_url")
                                putJsonObject("image_url") { put("url", "data:image/jpeg;base64,$jpegBase64") }
                            })
                        }
                    })
                }
            }.toString(),
        )

        AiProvider.GEMINI -> AiRequest(
            url = base(options) + "/models/" + options.model.trim().removePrefix("models/") + ":generateContent",
            headers = mapOf("x-goog-api-key" to options.key.trim()),
            body = buildJsonObject {
                putJsonArray("contents") {
                    add(buildJsonObject {
                        putJsonArray("parts") {
                            add(buildJsonObject { put("text", PROMPT) })
                            add(buildJsonObject {
                                putJsonObject("inline_data") { put("mime_type", "image/jpeg"); put("data", jpegBase64) }
                            })
                        }
                    })
                }
            }.toString(),
        )

        AiProvider.ANTHROPIC -> AiRequest(
            url = base(options) + "/messages",
            headers = mapOf("x-api-key" to options.key.trim(), "anthropic-version" to "2023-06-01"),
            body = buildJsonObject {
                put("model", options.model.trim())
                put("max_tokens", 120)
                putJsonArray("messages") {
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            add(buildJsonObject {
                                put("type", "image")
                                putJsonObject("source") { put("type", "base64"); put("media_type", "image/jpeg"); put("data", jpegBase64) }
                            })
                            add(buildJsonObject { put("type", "text"); put("text", PROMPT) })
                        }
                    })
                }
            }.toString(),
        )
    }

    fun modelsRequest(options: AiOptions): AiRequest = when (options.provider) {
        AiProvider.OPENAI, AiProvider.CUSTOM ->
            AiRequest(base(options) + "/models", mapOf("Authorization" to "Bearer ${options.key.trim()}"), null)
        AiProvider.GEMINI ->
            AiRequest(base(options) + "/models?pageSize=200", mapOf("x-goog-api-key" to options.key.trim()), null)
        AiProvider.ANTHROPIC ->
            AiRequest(base(options) + "/models?limit=200", mapOf("x-api-key" to options.key.trim(), "anthropic-version" to "2023-06-01"), null)
    }

    // ------------------------------------------------------------------- reading replies (pure)

    /** The description from a reply, tidied; null if the reply holds none. */
    fun parseDescription(provider: AiProvider, reply: String): String? {
        val root = runCatching { json.parseToJsonElement(reply).jsonObject }.getOrNull() ?: return null
        val text = runCatching {
            when (provider) {
                AiProvider.OPENAI, AiProvider.CUSTOM ->
                    root["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content
                AiProvider.GEMINI ->
                    root["candidates"]!!.jsonArray[0].jsonObject["content"]!!.jsonObject["parts"]!!.jsonArray
                        .mapNotNull { (it.jsonObject["text"] as? JsonPrimitive)?.content }.joinToString(" ")
                AiProvider.ANTHROPIC ->
                    root["content"]!!.jsonArray
                        .mapNotNull { part -> part.jsonObject.takeIf { (it["type"] as? JsonPrimitive)?.content == "text" }?.get("text")?.jsonPrimitive?.content }
                        .joinToString(" ")
            }
        }.getOrNull()
        return text?.let { tidy(it) }
    }

    /** Model names from a "list models" reply, likeliest picture-capable chat models first. */
    fun parseModels(provider: AiProvider, reply: String): List<String> {
        val root = runCatching { json.parseToJsonElement(reply).jsonObject }.getOrNull() ?: return emptyList()
        val names = runCatching {
            when (provider) {
                AiProvider.GEMINI -> root["models"]!!.jsonArray.mapNotNull { element ->
                    val model = element.jsonObject
                    val methods = (model["supportedGenerationMethods"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }
                    if (methods != null && "generateContent" !in methods) null
                    else model["name"]?.jsonPrimitive?.content?.removePrefix("models/")
                }
                else -> root["data"]!!.jsonArray.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }
            }
        }.getOrDefault(emptyList())
        // Leave out the kinds that plainly cannot describe a picture.
        val skip = listOf("embed", "tts", "whisper", "transcribe", "audio", "image", "dall-e", "moderation", "realtime", "live", "veo", "imagen", "lyria", "aqa", "robotics")
        return names.filter { name -> skip.none { it in name.lowercase() } }.distinct().sorted()
    }

    /** The service's own explanation of a refusal, if it gave one. */
    fun parseError(reply: String): String? {
        val root = runCatching { json.parseToJsonElement(reply).jsonObject }.getOrNull() ?: return null
        val error = root["error"] ?: return null
        return when (error) {
            is JsonObject -> (error["message"] as? JsonPrimitive)?.content
            is JsonPrimitive -> error.content
            else -> null
        }?.take(160)
    }

    /** One clean line, short enough to store as a private label on a Drive file. */
    fun tidy(text: String, maxLength: Int = 110): String? {
        var line = text.replace(Regex("\\s+"), " ").trim().trim('"', '\'', '“', '”', '*')
        if (line.isEmpty()) return null
        if (line.length > maxLength) line = line.take(maxLength - 1).trimEnd() + "…"
        return line
    }

    // ----------------------------------------------------------------------------- the network

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun run(request: AiRequest): String {
        val builder = Request.Builder().url(request.url)
        request.headers.forEach { (name, value) -> builder.header(name, value) }
        if (request.body != null) builder.post(request.body.toRequestBody("application/json".toMediaType()))
        val reply = try {
            http.newCall(builder.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val reason = parseError(text) ?: when (response.code) {
                        401, 403 -> "The key was refused"
                        404 -> "The address or model was not found"
                        429 -> "The service says the limit for this key has been reached"
                        else -> "The service answered ${response.code}"
                    }
                    throw AiException(reason)
                }
                text
            }
        } catch (e: AiException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw AiException("That address is not valid")
        } catch (e: Exception) {
            throw AiException("The service could not be reached")
        }
        return reply
    }

    suspend fun describe(options: AiOptions, jpeg: ByteArray): String = withContext(Dispatchers.IO) {
        if (options.key.isBlank() || options.model.isBlank()) throw AiException("Add a key and choose a model first")
        val reply = run(describeRequest(options, Base64.encodeToString(jpeg, Base64.NO_WRAP)))
        parseDescription(options.provider, reply) ?: throw AiException("The service sent no description")
    }

    suspend fun models(options: AiOptions): List<String> = withContext(Dispatchers.IO) {
        if (options.key.isBlank()) throw AiException("Add a key first")
        parseModels(options.provider, run(modelsRequest(options)))
    }
}
