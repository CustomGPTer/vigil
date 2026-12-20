// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.camera

import android.graphics.BitmapFactory
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import uk.jj.vigil.camera.EngineHub
import uk.jj.vigil.camera.EngineState
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.EventRecord
import uk.jj.vigil.core.EventStore
import uk.jj.vigil.core.EventType
import uk.jj.vigil.drive.AccountState
import uk.jj.vigil.drive.UploadStatus
import uk.jj.vigil.ui.components.PrimaryButton
import uk.jj.vigil.ui.components.StatusPill
import uk.jj.vigil.ui.components.VigilCard
import uk.jj.vigil.ui.theme.LocalVigilExtras
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private const val BLACKOUT_AFTER_MS = 30_000L

/**
 * The camera phone's own screen. Shows what the lens sees and what the camera is doing, then goes
 * black after 30 seconds to save power and the display. A tap brings it back.
 */
@Composable
fun CameraScreen(
    config: CameraConfig,
    store: EventStore,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onArmedChange: (Boolean) -> Unit,
    onSwitchLens: () -> Unit,
    onSettings: () -> Unit,
    account: AccountState,
    upload: UploadStatus,
    onSignIn: () -> Unit,
    onRecordings: () -> Unit,
) {
    val state by EngineHub.state.collectAsStateWithLifecycle()
    val events by store.events.collectAsStateWithLifecycle()
    val extras = LocalVigilExtras.current

    var lastTouch by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var blackout by remember { mutableStateOf(false) }

    LaunchedEffect(state.running, lastTouch) {
        blackout = false
        if (state.running) {
            delay(BLACKOUT_AFTER_MS)
            blackout = true
        }
    }
    ScreenPower(keepOn = state.running, dim = blackout)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        lastTouch = System.currentTimeMillis()
                    }
                }
            },
    ) {
        if (state.running && !blackout) LivePreview(Modifier.fillMaxSize())

        AnimatedVisibility(visible = !blackout, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize()) {
                // Top and bottom shading so the controls stay readable over any picture.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))),
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(360.dp)
                        .align(Alignment.BottomCenter)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000)))),
                )

                Row(
                    modifier = Modifier
                        .safeDrawingPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusPill(statusText(state), dot = statusColour(state, extras.ok, extras.warning, extras.recording))
                    if (state.recordingEvent) {
                        StatusPill(
                            "REC  " + EventType.headline(state.currentTypes).label,
                            dot = extras.recording, pulsing = true,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (state.running) {
                        FilledTonalIconButton(onClick = onSwitchLens) {
                            Icon(Icons.Rounded.Cameraswitch, contentDescription = "Switch lens")
                        }
                    }
                    FilledTonalIconButton(onClick = onRecordings) {
                        Icon(Icons.Rounded.VideoLibrary, contentDescription = "Recordings on this phone")
                    }
                    FilledTonalIconButton(onClick = onSettings) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .safeDrawingPadding()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    state.error?.let { ProblemCard(it) }
                    ControlCard(config, state, events, store, account, upload, onStart, onStop, onArmedChange, onSignIn, onRecordings)
                }
            }
        }

        if (blackout) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                        lastTouch = System.currentTimeMillis()
                    },
            )
        }
    }
}

@Composable
private fun ControlCard(
    config: CameraConfig,
    state: EngineState,
    events: List<EventRecord>,
    store: EventStore,
    account: AccountState,
    upload: UploadStatus,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onArmedChange: (Boolean) -> Unit,
    onSignIn: () -> Unit,
    onRecordings: () -> Unit,
) {
    VigilCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(config.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(detailLine(config, state), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (state.running) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    // What the camera is doing now, which a timetable or arm-when-away may have decided.
                    Switch(checked = state.armed, onCheckedChange = onArmedChange)
                    Text(
                        (if (state.armed) "Armed" else "Disarmed") + if (state.automaticArming) " · auto" else "",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        val latest = events.firstOrNull()
        if (latest != null) {
            Spacer(Modifier.height(16.dp))
            LatestEventRow(latest, eventsToday(events), store, onRecordings)
        }

        Spacer(Modifier.height(14.dp))
        DriveRow(account, upload, onSignIn)

        Spacer(Modifier.height(16.dp))
        if (state.running) {
            PrimaryButton("Stop watching", onStop, Modifier.fillMaxWidth(), icon = Icons.Rounded.Stop, danger = true)
        } else {
            PrimaryButton("Start watching", onStart, Modifier.fillMaxWidth(), icon = Icons.Rounded.PlayArrow)
        }
    }
}

@Composable
private fun LatestEventRow(event: EventRecord, today: Int, store: EventStore, onOpen: () -> Unit) {
    val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, event.id, event.thumbFile) {
        value = withContext(Dispatchers.IO) {
            event.thumbFile?.let { name ->
                runCatching { BitmapFactory.decodeFile(store.clipFile(name).absolutePath)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    // Tapping the last event opens the list of what is stored on this phone.
    Row(
        Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Recordings on this phone", onClick = onOpen),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(width = 84.dp, height = 56.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            val image = thumb
            if (image != null) {
                Image(image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Icon(Icons.Rounded.Videocam, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "Last: " + EventType.headline(event.types).label,
                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                TIME.format(Date(event.startMs)) + "  ·  " + durationText(event.durationMs) + "  ·  " +
                    if (today == 1) "1 event today" else "$today events today",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp),
        )
    }
}

/** One line saying where clips are going, with a sign-in button when they are not reaching Drive. */
@Composable
private fun DriveRow(account: AccountState, upload: UploadStatus, onSignIn: () -> Unit) {
    val signedIn = account.signedIn == true
    val text = when {
        account.setupMissing -> account.message ?: "Google sign-in is not set up"
        signedIn && upload.uploading -> "Uploading to Drive" +
            (if (upload.pending > 0) "  ·  ${upload.pending} to go" else "") +
            (upload.percent?.let { "  ·  $it%" } ?: "")
        signedIn && upload.message != null -> upload.message
        signedIn && upload.waitingForWifi && upload.pending > 0 -> "${upload.pending} waiting for Wi-Fi"
        signedIn && upload.pending > 0 -> "${upload.pending} waiting to upload"
        signedIn -> "Saving clips to Drive" + (account.email?.let { "  ·  $it" } ?: "")
        account.message != null -> account.message
        else -> "Not signed in. Clips can\u2019t be watched until you sign in"
    }
    if (!signedIn && !account.setupMissing) {
        // Without sign-in nothing reaches Drive and nothing can be watched, so this must not be easy to miss.
        androidx.compose.material3.Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.padding(start = 14.dp, top = 8.dp, end = 6.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.CloudOff, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = onSignIn) { Text("Sign in", color = MaterialTheme.colorScheme.onErrorContainer) }
            }
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (signedIn) Icons.Rounded.CloudDone else Icons.Rounded.CloudOff,
            contentDescription = null,
            tint = if (signedIn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text, modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ProblemCard(message: String) {
    VigilCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.error)
            Spacer(Modifier.width(12.dp))
            Text(
                "The camera reported a problem: $message",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** The live picture, drawn straight from the camera pipeline. */
@Composable
private fun LivePreview(modifier: Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            SurfaceView(context).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = Unit

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        EngineHub.engine?.attachPreview(holder.surface, width, height)
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        EngineHub.engine?.detachPreview()
                    }
                })
            }
        },
    )
}

/** Keeps the display awake while watching and drops it to minimum brightness during blackout. */
@Composable
private fun ScreenPower(keepOn: Boolean, dim: Boolean) {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(keepOn, dim) {
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            screenBrightness = if (dim) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        onDispose {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.attributes = window.attributes.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
    }
}

private fun statusText(state: EngineState): String = when {
    !state.running -> "Stopped"
    state.error != null -> "Problem"
    state.paused -> "Paused while you are home"
    !state.armed -> "Disarmed"
    else -> "Watching"
}

private fun statusColour(state: EngineState, ok: Color, warning: Color, problem: Color): Color = when {
    !state.running -> Color(0xFF9AA4B2)
    state.error != null -> problem
    !state.armed -> warning
    else -> ok
}

private fun detailLine(config: CameraConfig, state: EngineState): String {
    if (!state.running) return config.placement.label
    val parts = ArrayList<String>()
    state.pictureSize?.let { parts += "${it.width} × ${it.height}" }
    parts += if (state.microphone) "Microphone on" else "Microphone off"
    if (state.nightMode) parts += "Night mode" else if (state.lowLight) parts += "Low light"
    if (state.thermalLevel > 0) parts += "Phone hot, easing off"
    return parts.joinToString("  ·  ")
}

private fun eventsToday(events: List<EventRecord>): Int {
    val midnight = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    return events.count { it.startMs >= midnight }
}

private fun durationText(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(1)
    return if (seconds < 60) "${seconds}s" else "${seconds / 60}m ${seconds % 60}s"
}

private val TIME = SimpleDateFormat("HH:mm", Locale.UK)
