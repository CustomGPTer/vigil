// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

/** Which AI service the optional helper talks to. */
enum class AiProvider(val label: String, val defaultBase: String) {
    OPENAI("OpenAI", "https://api.openai.com/v1"),
    GEMINI("Google Gemini", "https://generativelanguage.googleapis.com/v1beta"),
    ANTHROPIC("Anthropic", "https://api.anthropic.com/v1"),
    CUSTOM("Other", ""),
}

/** The AI helper's settings. Kept only on the camera phone; the key never goes to Drive. */
data class AiOptions(
    val on: Boolean = false,
    val provider: AiProvider = AiProvider.OPENAI,
    /** Only for [AiProvider.CUSTOM], or to override a service's usual address. */
    val baseUrl: String = "",
    val key: String = "",
    val model: String = "",
) {
    val ready: Boolean get() = on && key.isNotBlank() && model.isNotBlank() && (provider != AiProvider.CUSTOM || baseUrl.isNotBlank())
}

/** Ways out to other equipment on the user's own network. Kept only on the camera phone. */
data class LinksOut(
    val webhookUrl: String = "",
    val webhookSecret: String = "",
    val streamOn: Boolean = false,
    val streamPassword: String = "",
) {
    val webhookReady: Boolean get() = webhookUrl.isNotBlank()
    val streamReady: Boolean get() = streamOn && streamPassword.length >= MIN_STREAM_PASSWORD

    companion object {
        const val MIN_STREAM_PASSWORD = 6
        const val STREAM_USER = "vigil"
        const val STREAM_PORT = 8554
    }
}
