// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.vigil.BuildConfig
import uk.jj.vigil.VigilApp
import uk.jj.vigil.camera.EngineHub
import uk.jj.vigil.camera.ai.AiException
import uk.jj.vigil.camera.ai.AiHelper
import uk.jj.vigil.camera.links.Webhook
import uk.jj.vigil.core.AiOptions
import uk.jj.vigil.core.AiProvider
import uk.jj.vigil.core.Alert
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.ClipCrypto
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.LinksOut
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface

/** This phone's address on the home network, for telling other equipment where to find it. */
private fun localAddress(): String? = runCatching {
    NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }?.hostAddress
}.getOrNull()

@Composable
private fun Problem(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
}

// --------------------------------------------------------------------------------- links out

/** Ways for other equipment on the user's own network to use this camera. Camera phone only. */
@Composable
fun LinksOutScreen(app: VigilApp, cameraName: String, cameraId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val links by app.settings.linksOut.collectAsStateWithLifecycle(initialValue = LinksOut())
    val running by EngineHub.state.collectAsStateWithLifecycle()
    var hookResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    fun save(next: LinksOut) { scope.launch { app.settings.setLinksOut(next) } }

    SettingsScaffold("Links to other equipment", onBack) {
        SettingsSection(
            "Video stream on your Wi-Fi (RTSP)",
            note = "For a video recorder, a home hub or a player such as VLC on the same network. Video only, no sound. In the player choose " +
                "\"RTSP over TCP\". Anyone on your Wi-Fi who has the password can watch, and anything recording the stream keeps its own " +
                "copies outside Vigil. The stream stops while \"pause when home\" is in force.",
        ) {
            SecretRow(
                "Stream password", links.streamPassword, { value -> save(links.copy(streamPassword = value, streamOn = links.streamOn && value.length >= LinksOut.MIN_STREAM_PASSWORD)) },
                maxLength = 40, minLength = LinksOut.MIN_STREAM_PASSWORD, helper = "At least ${LinksOut.MIN_STREAM_PASSWORD} characters. Letters and numbers work in every player.",
            )
            RowDivider()
            SwitchRow(
                "Stream on", links.streamOn, { on -> save(links.copy(streamOn = on)) },
                subtitle = if (links.streamPassword.length < LinksOut.MIN_STREAM_PASSWORD) "Set a password first." else "Runs while this camera is watching.",
                enabled = links.streamPassword.length >= LinksOut.MIN_STREAM_PASSWORD,
            )
            if (links.streamReady) {
                RowDivider()
                val address = remember(running.running) { localAddress() }
                if (address == null) {
                    InfoRow("Not on Wi-Fi", subtitle = "Connect this phone to your Wi-Fi to get the stream's address.")
                } else {
                    val url = "rtsp://${LinksOut.STREAM_USER}:${links.streamPassword}@$address:${LinksOut.STREAM_PORT}/live"
                    Column(
                        Modifier.fillMaxWidth().clickable {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Vigil stream address", url))
                        }.padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("Address (tap to copy)", style = MaterialTheme.typography.bodyLarge)
                        Text(url, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            "User name ${LinksOut.STREAM_USER}, port ${LinksOut.STREAM_PORT}. The address can change if your router gives this phone a new one; reserve it in the router to keep it fixed." +
                                if (running.running) "" else " Start watching for the stream to run.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        SettingsSection(
            "Webhook",
            note = "When this camera raises an alert, a short notice (what, which camera, when; never a picture) is sent to the web address you " +
                "enter, for example a home automation hub. With a secret set, each notice carries an X-Vigil-Signature header (HMAC-SHA256 of " +
                "the body) so the receiver can check it came from this camera.",
        ) {
            TextRow("Web address to tell", links.webhookUrl, { value -> hookResult = null; save(links.copy(webhookUrl = value)) }, maxLength = 300, allowBlank = true)
            if (links.webhookUrl.isNotBlank() && !Webhook.isValidUrl(links.webhookUrl)) Problem("That does not look like a web address. It should start with https:// or http://")
            RowDivider()
            SecretRow("Secret (optional)", links.webhookSecret, { value -> save(links.copy(webhookSecret = value)) }, maxLength = 100)
            if (Webhook.isValidUrl(links.webhookUrl)) {
                RowDivider()
                ActionRow(if (testing) "Sending…" else "Send a test notice", onClick = {
                    if (testing) return@ActionRow
                    testing = true
                    hookResult = null
                    scope.launch {
                        val test = Alert("test_${System.currentTimeMillis()}", cameraId, cameraName, setOf(EventType.MOTION), System.currentTimeMillis())
                        val problem = Webhook.send(links.webhookUrl, links.webhookSecret, Webhook.body(test, BuildConfig.VERSION_NAME), BuildConfig.VERSION_NAME)
                        hookResult = problem ?: "Sent. The address accepted it."
                        testing = false
                    }
                })
                hookResult?.let { InfoRow(it) }
            }
        }
    }
}

// --------------------------------------------------------------------------------- AI helper

/** The optional AI helper's settings. Camera phone only; the key stays on this phone. */
@Composable
fun AiHelperScreen(app: VigilApp, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val options by app.settings.ai.collectAsStateWithLifecycle(initialValue = AiOptions())
    var models by remember { mutableStateOf<List<String>?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    fun save(next: AiOptions) { scope.launch { app.settings.setAi(next) } }

    SettingsScaffold("AI helper", onBack) {
        Text(
            "Adds a one-line description to alerts and recordings, such as \"A courier leaves a parcel at the door\". It is off unless you switch it on.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 6.dp),
        )
        SettingsSection(
            "What happens when it is on",
            note = "You need your own account and key with the service. Vigil's developer never sees the key or the pictures.",
        ) {
            InfoRow("One still picture per event leaves this phone", subtitle = "It goes straight to the AI service you choose, under that service's own privacy terms. Privacy masks are blacked out on it first.")
            RowDivider()
            InfoRow("The service charges your key", subtitle = "At most one request every 15 seconds, and only for events you would be alerted to.")
        }

        SettingsSection("Service") {
            ChoiceRow(
                "Which service", AiProvider.entries.map { it to it.label }, options.provider,
                onChange = { provider -> models = null; save(options.copy(provider = provider, model = "", on = false)) },
                subtitle = if (options.provider == AiProvider.CUSTOM) "Any service that speaks the OpenAI chat format, including one running on your own computer." else null,
            )
            if (options.provider == AiProvider.CUSTOM) {
                RowDivider()
                TextRow("Service address", options.baseUrl, { save(options.copy(baseUrl = it)) }, maxLength = 200, allowBlank = true)
            }
            RowDivider()
            SecretRow("Your key", options.key, { value -> models = null; save(options.copy(key = value, on = options.on && value.isNotEmpty())) })
            RowDivider()
            TextRow("Model", options.model, { save(options.copy(model = it)) }, maxLength = 100, allowBlank = true)
            ActionRow(
                if (busy == "models") "Asking the service…" else "Choose from the service's models",
                subtitle = "Pick one that accepts pictures. The service's small, fast models are usually plenty and cost least.",
                onClick = {
                    if (busy != null) return@ActionRow
                    busy = "models"
                    problem = null
                    scope.launch {
                        try {
                            models = AiHelper.models(options).also { if (it.isEmpty()) problem = "The service listed no models. Type the model's name instead." }
                        } catch (e: AiException) {
                            problem = e.message
                        }
                        busy = null
                    }
                },
            )
        }

        SettingsSection("Use") {
            val complete = options.copy(on = true).ready
            SwitchRow(
                "Describe events", options.on, { on -> save(options.copy(on = on)) },
                subtitle = if (complete) "Descriptions appear on alerts a few seconds after they arrive." else "Add a key and choose a model first.",
                enabled = complete || options.on,
            )
            if (complete) {
                RowDivider()
                ActionRow(
                    if (busy == "try") "Asking the service…" else "Try it on what the camera sees now",
                    subtitle = "Sends one picture. The camera must be watching.",
                    onClick = {
                        if (busy != null) return@ActionRow
                        busy = "try"
                        problem = null
                        result = null
                        scope.launch {
                            try {
                                val picture = EngineHub.engine?.freshStill(maxAgeMs = 30_000)
                                    ?: run { kotlinx.coroutines.delay(1_500); EngineHub.engine?.freshStill(maxAgeMs = 30_000) }
                                if (picture == null) {
                                    problem = "There is no picture yet. Start watching, wait a few seconds and try again."
                                } else {
                                    val jpeg = withContext(Dispatchers.Default) {
                                        ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
                                    }
                                    result = AiHelper.describe(options.copy(on = true), jpeg)
                                }
                            } catch (e: AiException) {
                                problem = e.message
                            }
                            busy = null
                        }
                    },
                )
            }
            result?.let { InfoRow("The service said", subtitle = it) }
            problem?.let { Problem(it) }
        }
    }

    models?.takeIf { it.isNotEmpty() }?.let { list ->
        AlertDialog(
            onDismissRequest = { models = null },
            title = { Text("Choose a model") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    list.forEach { name ->
                        Text(
                            name, style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.fillMaxWidth().clickable { save(options.copy(model = name)); models = null }.padding(vertical = 12.dp),
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { models = null }) { Text("Cancel") } },
        )
    }
}

// --------------------------------------------------------------------------------- encryption

/** Switches encryption of this camera's recordings on or off. Camera phone only. */
@Composable
fun EncryptionScreen(app: VigilApp, config: CameraConfig, onChange: (CameraConfig) -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var choosing by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    val hasPassphrase by produceState(true, config.encryptClips, working) { value = app.settings.clipPassphrase(config.id) != null }

    SettingsScaffold("Encrypt recordings", onBack) {
        Text(
            "Seals this camera's clips, thumbnails and time-lapses on this phone before they go to Google Drive, so they can only be opened with a passphrase you choose.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 6.dp),
        )
        SettingsSection("Before you switch it on") {
            InfoRow("A forgotten passphrase cannot be recovered", subtitle = "Not by you, not by Google and not by Vigil's developer. The recordings made with it are lost.")
            RowDivider()
            InfoRow("Recordings will not play in Google Drive itself", subtitle = "They play in Vigil and in the web viewer, once the passphrase has been typed there. It is typed once on each phone and kept on that phone only.")
            RowDivider()
            InfoRow("What is not sealed", subtitle = "Live view is already encrypted between your phones. The small still picture on the viewer's home screen is not sealed. Alert pictures are left out altogether while this is on.")
        }
        SettingsSection("This camera") {
            if (config.encryptClips) {
                InfoRow("Encryption is on", subtitle = if (hasPassphrase) "New recordings are sealed before upload." else "The passphrase is missing from this phone, so uploads are waiting. Switch off and on again to set it.")
                RowDivider()
                ActionRow(
                    "Switch encryption off", onClick = { onChange(config.copy(encryptClips = false)) },
                    subtitle = "New recordings go to Drive as ordinary video. Recordings already sealed stay sealed and still need the passphrase.",
                )
            } else {
                ActionRow(
                    if (working) "Setting up…" else "Switch encryption on", onClick = { if (!working) choosing = true },
                    subtitle = "You will choose a passphrase. Recordings already in Drive are left as they are.",
                )
            }
        }
    }

    if (choosing) {
        var first by remember { mutableStateOf("") }
        var second by remember { mutableStateOf("") }
        val valid = first.length >= MIN_PASSPHRASE && first == second
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text("Choose a passphrase") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("At least $MIN_PASSPHRASE characters. Several unrelated words work well. Write it down somewhere safe: without it the recordings cannot be opened.", style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        value = first, onValueChange = { first = it.take(100) }, label = { Text("Passphrase") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    OutlinedTextField(
                        value = second, onValueChange = { second = it.take(100) }, label = { Text("Passphrase again") }, singleLine = true,
                        isError = second.isNotEmpty() && second != first,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = valid, onClick = {
                    val passphrase = first
                    choosing = false
                    working = true
                    scope.launch {
                        // A fresh salt each time encryption is switched on. Only the salt and a short
                        // fingerprint of the key go to Drive; the passphrase stays on this phone.
                        val salt = ClipCrypto.newSalt()
                        val check = withContext(Dispatchers.Default) { ClipCrypto.keyCheck(ClipCrypto.deriveKey(passphrase, salt)) }
                        app.settings.setClipPassphrase(config.id, passphrase)
                        onChange(config.copy(encryptClips = true, encSalt = ClipCrypto.hex(salt), encCheck = check))
                        working = false
                    }
                }) { Text("Switch on") }
            },
            dismissButton = { TextButton(onClick = { choosing = false }) { Text("Cancel") } },
        )
    }
}

private const val MIN_PASSPHRASE = 10

// --------------------------------------------------------------------------------- licences

private class Component(val name: String, val owner: String, val licence: String)

private val COMPONENTS = listOf(
    Component("Android Jetpack (Compose, CameraX, Lifecycle, DataStore, Core, Activity, Credentials)", "The Android Open Source Project", "Apache License 2.0"),
    Component("Kotlin, kotlinx.coroutines and kotlinx.serialization", "JetBrains s.r.o. and contributors", "Apache License 2.0"),
    Component("Material Icons", "Google LLC", "Apache License 2.0"),
    Component("MediaPipe Tasks", "The MediaPipe Authors", "Apache License 2.0"),
    Component("TensorFlow Lite runtime", "The TensorFlow Authors", "Apache License 2.0"),
    Component("EfficientDet-Lite0 object detection model", "Google LLC", "Apache License 2.0"),
    Component("YAMNet sound classification model", "Google LLC", "Apache License 2.0"),
    Component("OkHttp and Okio", "Square, Inc.", "Apache License 2.0"),
    Component("Stream WebRTC Android", "Stream.io, Inc.", "Apache License 2.0"),
    Component("WebRTC", "The WebRTC project authors", "BSD 3-Clause License"),
    Component("Protocol Buffers", "Google Inc.", "BSD 3-Clause License"),
    Component("Google Play services (sign-in, location)", "Google LLC", "Android Software Development Kit License"),
)

/** The open-source software Vigil is built with, and the licences it is used under. */
@Composable
fun LicencesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var reading by remember { mutableStateOf<Pair<String, String>?>(null) }
    val scope = rememberCoroutineScope()
    fun open(title: String, asset: String) {
        scope.launch {
            val text = withContext(Dispatchers.IO) { runCatching { context.assets.open(asset).bufferedReader().use { it.readText() } }.getOrDefault("") }
            reading = title to text
        }
    }

    reading?.let { (title, text) ->
        SettingsScaffold(title, onBack = { reading = null }) {
            SelectionContainer {
                Text(text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.padding(horizontal = 6.dp))
            }
        }
        return
    }

    SettingsScaffold("Open-source licences", onBack) {
        Text(
            "Vigil is built with the software below. Each part is used under its own licence, which takes priority over Vigil's terms for that part.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 6.dp),
        )
        SettingsSection("Components") {
            COMPONENTS.forEachIndexed { index, part ->
                if (index > 0) RowDivider()
                InfoRow(part.name, subtitle = "${part.owner}  ·  ${part.licence}")
            }
        }
        SettingsSection("Licence texts") {
            ActionRow("Apache License 2.0", onClick = { open("Apache License 2.0", "licences/apache-2.0.txt") })
            RowDivider()
            ActionRow("BSD 3-Clause License", onClick = { open("BSD 3-Clause License", "licences/bsd-3-clause.txt") }, subtitle = "As applied to WebRTC (copyright 2011 The WebRTC project authors) and Protocol Buffers (copyright 2008 Google Inc.).")
        }
    }
}
