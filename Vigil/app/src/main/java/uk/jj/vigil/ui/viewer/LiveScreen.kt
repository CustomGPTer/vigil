// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.viewer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.History
import uk.jj.vigil.core.Modes
import uk.jj.vigil.core.Placement
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.ConnectionMode
import uk.jj.vigil.ui.settings.CameraSettingsScreen
import android.Manifest
import android.content.pm.PackageManager
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import uk.jj.vigil.VigilApp
import uk.jj.vigil.live.LiveStage
import uk.jj.vigil.live.Rtc
import uk.jj.vigil.live.ViewerLive
import uk.jj.vigil.live.ViewerLiveState
import uk.jj.vigil.ui.components.StatusPill
import uk.jj.vigil.ui.components.VigilCard
import uk.jj.vigil.ui.theme.LocalVigilExtras

/** Live view of one camera, with talk-back and the controls that act on the camera straight away. */
@Composable
fun LiveScreen(app: VigilApp, cameraId: String, fullControl: Boolean, onBack: () -> Unit, onRecordings: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cameras by app.viewerRepo.list.collectAsStateWithLifecycle()
    val beacon = cameras.cameras.firstOrNull { it.id == cameraId }
    val name = beacon?.name ?: "Camera"

    // null until the saved choice has been read, so the session starts in the right mode.
    val mode by remember { app.settings.connectionMode.map<ConnectionMode, ConnectionMode?> { it } }.collectAsStateWithLifecycle(initialValue = null)
    val wifiOnly = mode == ConnectionMode.WIFI_ONLY
    // This phone's id goes with every instruction, so the camera can check this phone's role.
    val sender by produceState<String?>(null) { value = app.settings.deviceId() }
    val live = remember(cameraId, wifiOnly, sender, fullControl) {
        ViewerLive(context.applicationContext, app.account, app.viewerRepo, cameraId, wifiOnly, sender, canTalk = fullControl)
    }
    val state by live.state.collectAsStateWithLifecycle()
    val video by live.video.collectAsStateWithLifecycle()

    // Ask for the microphone once, before linking, so talk-back is ready from the start. Declining
    // is fine: the session is then listen-only.
    var micAsked by rememberSaveable { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ready = true }
    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted || micAsked) {
            ready = true
        } else {
            micAsked = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    DisposableEffect(live, ready, mode != null, sender != null) {
        if (ready && mode != null && sender != null) live.start(scope)
        onDispose { live.stop(app.appScope) }
    }

    // The arm switch follows what the camera itself reports, except just after it was changed here.
    val reportedArmed = beacon?.armed
    LaunchedEffect(live, reportedArmed, state.armed) {
        if (reportedArmed != null && state.armed != reportedArmed) {
            delay(live.armedSettleRemainingMs())
            live.onReportedArmed(reportedArmed)
        }
    }
    LaunchedEffect(state.note) {
        if (state.note != null) {
            delay(5_000)
            live.clearNote()
        }
    }

    // This camera's settings, changed from here. The live link carries on underneath.
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val remote = remember(cameraId) { RemoteSettings(app) }
    val shownConfig = remote.draft ?: beacon?.config
    if (showSettings && shownConfig != null && fullControl) {
        CameraSettingsScreen(
            config = shownConfig,
            onChange = { remote.change(it) },
            still = state.still ?: cameras.stills[cameraId],
            onBack = { showSettings = false },
            notice = remote.problem ?: if (beacon?.isOnline(System.currentTimeMillis()) == true) {
                "Changes reach the camera within a few seconds."
            } else {
                "This camera is offline. Changes are applied when it is next online."
            },
            onVoiceRecorded = { file ->
                runCatching { app.viewerRepo.sendVoice(cameraId, withContext(Dispatchers.IO) { file.readBytes() }) }.isSuccess
            },
        )
        return
    }

    KeepScreenOn()
    BackHandler(onBack = onBack)
    var showPhrases by remember { mutableStateOf(false) }
    var confirmSiren by remember { mutableStateOf(false) }
    var listening by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val track = video
        when {
            state.stage == LiveStage.LIVE && track != null -> LiveVideo(track, Modifier.fillMaxSize())
            state.still != null -> Image(
                state.still!!.asImageBitmap(), contentDescription = "Latest still from $name",
                contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize(),
            )
        }

        if (state.stage == LiveStage.CONNECTING && state.still == null) {
            CircularProgressIndicator(Modifier.align(Alignment.Center).size(36.dp), strokeWidth = 3.dp, color = Color.White)
        }

        Box(
            Modifier
                .fillMaxWidth()
                .height(130.dp)
                .background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))),
        )
        TopBar(name, state, onBack, onRecordings, onSettings = if (shownConfig != null && fullControl) ({ showSettings = true }) else null, Modifier.safeDrawingPadding())

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            StageNote(state)
            state.note?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = Color.White, modifier = Modifier.align(Alignment.CenterHorizontally))
            }
            if (!fullControl && state.stage != LiveStage.SIGNED_OUT) {
                Text(
                    "This phone is view only.", style = MaterialTheme.typography.bodySmall, color = Color(0xCCFFFFFF),
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
            if (fullControl && state.stage != LiveStage.SIGNED_OUT) {
                GuardRow(
                    armed = state.armed ?: reportedArmed,
                    sirenOn = state.sirenOn,
                    onArm = { live.setArmed(app.appScope, it) },
                    onSiren = { if (state.sirenOn) live.setSiren(app.appScope, false) else confirmSiren = true },
                    onFlash = { live.flash(app.appScope) },
                )
            }
            if (state.stage == LiveStage.LIVE) {
                Controls(
                    state, live, fullControl, onPhrases = { showPhrases = true },
                    // A baby monitor never needs the torch; it gets "listen with the screen dark" instead.
                    onListen = if (beacon?.placement == Placement.BABY) ({ listening = true }) else null,
                )
            }
        }

        if (listening) {
            ListenOnly(name, live = state.stage == LiveStage.LIVE, onWake = { listening = false })
        }
    }

    if (confirmSiren) {
        AlertDialog(
            onDismissRequest = { confirmSiren = false },
            title = { Text("Sound the siren?") },
            text = { Text("$name plays a loud alarm at full volume for 30 seconds, or until you stop it.") },
            confirmButton = { TextButton(onClick = { confirmSiren = false; live.setSiren(app.appScope, true) }) { Text("Sound it") } },
            dismissButton = { TextButton(onClick = { confirmSiren = false }) { Text("Cancel") } },
        )
    }

    if (showPhrases) {
        PhraseSheet(
            Modes.phrases(beacon?.placement ?: Placement.INDOOR),
            onDismiss = { showPhrases = false },
            onSay = { text ->
                live.say(text)
                showPhrases = false
            },
            onWarn = if (shownConfig?.ownVoice == true) ({ live.warn(app.appScope); showPhrases = false }) else null,
        )
    }
}

/** Holds settings changed from a viewer and sends them on, a moment after the last change. */
private class RemoteSettings(private val app: VigilApp) {
    var draft by mutableStateOf<CameraConfig?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    private var sending: Job? = null

    fun change(config: CameraConfig) {
        draft = config
        problem = null
        sending?.cancel()
        // Sent from the app's own scope so a change still goes if the screen is left straight away.
        sending = app.appScope.launch {
            delay(800)
            val sent = runCatching { app.viewerRepo.sendConfig(config) }
            if (sent.exceptionOrNull() is CancellationException) return@launch
            if (sent.isFailure) problem = "The last change could not be sent. Check your connection and change it again."
        }
    }
}

/** Arm switch, siren and torch flash: these work without a direct link too, a few seconds slower. */
@Composable
private fun GuardRow(armed: Boolean?, sirenOn: Boolean, onArm: (Boolean) -> Unit, onSiren: () -> Unit, onFlash: () -> Unit) {
    val extras = LocalVigilExtras.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        val isArmed = armed == true
        GuardButton(
            if (isArmed) Icons.Rounded.Shield else Icons.Outlined.Shield,
            when (armed) { true -> "Armed"; false -> "Disarmed"; null -> "Arm" },
            container = if (isArmed) extras.ok.copy(alpha = 0.9f) else Color(0x33FFFFFF),
            content = if (isArmed) Color(0xFF00382A) else Color.White,
            modifier = Modifier.weight(1f),
        ) { onArm(!isArmed) }
        GuardButton(
            Icons.Rounded.Campaign, if (sirenOn) "Stop siren" else "Siren",
            container = if (sirenOn) extras.recording else Color(0x33FFFFFF), content = Color.White,
            modifier = Modifier.weight(1f), onClick = onSiren,
        )
        GuardButton(
            Icons.Rounded.FlashOn, "Flash torch",
            container = Color(0x33FFFFFF), content = Color.White,
            modifier = Modifier.weight(1f), onClick = onFlash,
        )
    }
}

@Composable
private fun GuardButton(icon: ImageVector, label: String, container: Color, content: Color, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = modifier.height(48.dp), shape = MaterialTheme.shapes.medium, color = container, contentColor = content) {
        Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun TopBar(
    name: String, state: ViewerLiveState, onBack: () -> Unit, onRecordings: () -> Unit, onSettings: (() -> Unit)?, modifier: Modifier,
) {
    val extras = LocalVigilExtras.current
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White)) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
        }
        Text(
            name, style = MaterialTheme.typography.titleMedium, color = Color.White,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
        )
        StatusPill(
            text = when (state.stage) {
                LiveStage.CONNECTING -> "Connecting"
                LiveStage.LIVE -> "Live"
                LiveStage.SNAPSHOTS -> "Stills"
                LiveStage.OFFLINE -> "Offline"
                LiveStage.SIGNED_OUT -> "Signed out"
            },
            dot = when (state.stage) {
                LiveStage.LIVE -> extras.ok
                LiveStage.CONNECTING, LiveStage.SNAPSHOTS -> extras.warning
                else -> Color(0xFF9AA4B2)
            },
            pulsing = state.stage == LiveStage.CONNECTING,
        )
        IconButton(onClick = onRecordings, colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White)) {
            Icon(Icons.Rounded.History, contentDescription = "Recordings")
        }
        if (onSettings != null) {
            IconButton(onClick = onSettings, colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White)) {
                Icon(Icons.Rounded.Settings, contentDescription = "Camera settings")
            }
        } else {
            Spacer(Modifier.width(8.dp))
        }
    }
}

/** One plain sentence saying what the viewer is looking at when it is not a normal live picture. */
@Composable
private fun StageNote(state: ViewerLiveState) {
    val text = when (state.stage) {
        LiveStage.CONNECTING -> "Linking to the camera. This can take up to 20 seconds."
        LiveStage.SNAPSHOTS -> "A direct link could not be made on this network, so you are seeing a fresh still every few seconds. Vigil keeps trying for live video."
        LiveStage.OFFLINE -> "This camera is not answering. Check that it is switched on, online and watching. This is the last picture it sent."
        LiveStage.SIGNED_OUT -> "Sign in to Google on the home screen to watch this camera."
        LiveStage.LIVE -> return
    }
    VigilCard(Modifier.fillMaxWidth()) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun Controls(state: ViewerLiveState, live: ViewerLive, fullControl: Boolean, onPhrases: () -> Unit, onListen: (() -> Unit)?) {
    val extras = LocalVigilExtras.current
    if (!fullControl) {
        // A view-only phone watches and listens; nothing here reaches the camera.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            SmallControl(
                if (state.muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                if (state.muted) "Unmute" else "Mute",
            ) { live.setMuted(!state.muted) }
            if (onListen != null) SmallControl(Icons.Rounded.Hearing, "Listen", onClick = onListen)
        }
        return
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SmallControl(
            if (state.muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
            if (state.muted) "Unmute" else "Mute",
        ) { live.setMuted(!state.muted) }
        SmallControl(Icons.AutoMirrored.Rounded.Chat, "Phrases", onClick = onPhrases)

        // Hold to talk: the microphone is live only while the button is held down.
        val talking = state.talking || state.callOpen
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier
                    .size(76.dp)
                    .clip(CircleShape)
                    .background(if (talking) extras.recording else MaterialTheme.colorScheme.primary)
                    .pointerInput(state.micAvailable, state.callOpen) {
                        if (state.micAvailable && !state.callOpen) {
                            detectTapGestures(onPress = {
                                live.setTalking(true)
                                tryAwaitRelease()
                                live.setTalking(false)
                            })
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Mic, contentDescription = "Hold to talk",
                    tint = if (talking) Color.White else MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(32.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                when {
                    !state.micAvailable -> "Microphone off"
                    state.callOpen -> "Call open"
                    state.talking -> "Talking"
                    else -> "Hold to talk"
                },
                style = MaterialTheme.typography.labelSmall, color = Color.White, textAlign = TextAlign.Center,
            )
        }

        SmallControl(
            if (state.callOpen) Icons.Rounded.CallEnd else Icons.Rounded.Call,
            if (state.callOpen) "End call" else "Call",
            enabled = state.micAvailable,
            highlighted = state.callOpen,
        ) { live.setCallOpen(!state.callOpen) }
        if (onListen != null) {
            SmallControl(Icons.Rounded.Hearing, "Listen", onClick = onListen)
        } else {
            SmallControl(
                if (state.torchOn) Icons.Rounded.FlashlightOn else Icons.Rounded.FlashlightOff,
                "Torch", highlighted = state.torchOn,
            ) { live.setTorch(!state.torchOn) }
        }
        SmallControl(Icons.Rounded.Cameraswitch, "Lens") { live.switchLens() }
    }
}

@Composable
private fun SmallControl(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledTonalIconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.size(48.dp),
            colors = if (highlighted) {
                IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color(0x33FFFFFF), contentColor = Color.White)
            },
        ) { Icon(icon, contentDescription = label) }
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = Color.White, maxLines = 1)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhraseSheet(phrases: List<String>, onDismiss: () -> Unit, onSay: (String) -> Unit, onWarn: (() -> Unit)?) {
    var custom by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Say through the camera", style = MaterialTheme.typography.titleLarge)
            Text(
                "The camera phone speaks the phrase out loud.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(
                value = custom,
                onValueChange = { custom = it.take(200) },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Type your own") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (custom.isNotBlank()) onSay(custom.trim()) }),
                trailingIcon = {
                    IconButton(onClick = { if (custom.isNotBlank()) onSay(custom.trim()) }, enabled = custom.isNotBlank()) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Say it")
                    }
                },
            )
            if (onWarn != null) {
                Surface(
                    onClick = onWarn, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Play my recorded warning", style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    )
                }
            }
            phrases.forEach { phrase ->
                Surface(
                    onClick = { onSay(phrase) },
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(phrase, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp))
                }
            }
        }
    }
}

/**
 * Baby-monitor listening: the screen goes dark and dim so it can sit on a bedside table all night,
 * while the sound from the camera carries on. A tap brings the picture back.
 */
@Composable
private fun ListenOnly(name: String, live: Boolean, onWake: () -> Unit) {
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        window?.let { w -> w.attributes = w.attributes.apply { screenBrightness = 0.01f } }
        onDispose {
            window?.let { w -> w.attributes = w.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE } }
        }
    }
    BackHandler(onBack = onWake)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onWake),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Rounded.Hearing, contentDescription = null, tint = Color(0xFF5C6670), modifier = Modifier.size(40.dp))
            Text(
                if (live) "Listening to $name" else "Reconnecting to $name",
                style = MaterialTheme.typography.titleMedium, color = Color(0xFF7C8793),
            )
            Text("Tap to show the picture", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF5C6670))
        }
    }
}

/** The moving picture, drawn by the link's own renderer. */
@Composable
private fun LiveVideo(track: VideoTrack, modifier: Modifier) {
    val context = LocalContext.current
    val renderer = remember {
        SurfaceViewRenderer(context).apply {
            init(Rtc.egl(context), null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            setEnableHardwareScaler(true)
        }
    }
    DisposableEffect(track) {
        runCatching { track.addSink(renderer) }
        // The track may already have been closed with the link by the time this runs.
        onDispose { runCatching { track.removeSink(renderer) } }
    }
    DisposableEffect(Unit) { onDispose { renderer.release() } }
    AndroidView(factory = { renderer }, modifier = modifier)
}

@Composable
private fun KeepScreenOn() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(Unit) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}
