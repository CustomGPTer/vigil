// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.viewer

import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.launch
import uk.jj.vigil.core.CameraConfig
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Timelapse
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import uk.jj.vigil.VigilApp
import uk.jj.vigil.core.Clip
import uk.jj.vigil.core.ClipFilter
import uk.jj.vigil.core.DayRecordings
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.Recordings
import uk.jj.vigil.drive.NotSignedInException
import uk.jj.vigil.ui.components.VigilCard
import uk.jj.vigil.ui.theme.LocalVigilExtras
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private sealed interface DayState {
    data object Loading : DayState
    data class Loaded(val recordings: DayRecordings) : DayState
    data class Failed(val message: String) : DayState
}

/** What is being played, if anything. */
private sealed interface Playing {
    data class Event(val clip: Clip) : Playing
    data class Film(val day: String, val fileId: String, val encrypted: Boolean) : Playing
}

/**
 * One camera's recordings, a day at a time: a strip showing when things happened across the 24
 * hours, the day's time-lapse, and the clips themselves.
 */
@Composable
fun TimelineScreen(app: VigilApp, cameraId: String, fullControl: Boolean, onBack: () -> Unit) {
    val cameras by app.viewerRepo.list.collectAsStateWithLifecycle()
    val beacon = cameras.cameras.firstOrNull { it.id == cameraId }
    val name = beacon?.name ?: "Camera"
    val keepDays = (beacon?.config?.retentionDays ?: 30).coerceIn(1, 90)

    val days = remember(keepDays) { recentDays(keepDays) }
    var day by rememberSaveable { mutableStateOf(days.first().key) }
    var filter by rememberSaveable { mutableStateOf(ClipFilter.ALL) }
    var reload by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf<Playing?>(null) }
    var askPassphrase by remember { mutableStateOf(false) }
    // Whether this phone has been given the passphrase for this camera's encrypted recordings.
    val hasPassphrase by produceState(true, cameraId, reload) { value = app.library.hasPassphrase(cameraId) }

    val state by produceState<DayState>(DayState.Loading, cameraId, day, reload) {
        value = DayState.Loading
        value = try {
            DayState.Loaded(app.library.day(cameraId, day))
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSignedInException) {
            DayState.Failed("Sign in to Google on the home screen to see recordings.")
        } catch (e: Exception) {
            DayState.Failed("Recordings could not be loaded. Check your connection and try again.")
        }
    }

    when (val now = playing) {
        is Playing.Event -> {
            PlayerScreen(
                app = app,
                title = now.clip.headline.label,
                subtitle = "$name  ·  " + DAY_LONG.format(Date(now.clip.startMs)) + "  ·  " + CLOCK_SECONDS.format(Date(now.clip.startMs)),
                cameraId = cameraId,
                fileId = now.clip.fileId,
                encrypted = now.clip.encrypted,
                shareName = "$name ${FILE_STAMP.format(Date(now.clip.startMs))} ${now.clip.headline.label}.mp4",
                clip = now.clip,
                canEdit = fullControl,
                onChanged = { reload++ },
                onBack = { playing = null },
            )
            return
        }
        is Playing.Film -> {
            PlayerScreen(
                app = app,
                title = "Time-lapse",
                subtitle = "$name  ·  " + (days.firstOrNull { it.key == now.day }?.label ?: now.day),
                cameraId = cameraId,
                fileId = now.fileId,
                encrypted = now.encrypted,
                shareName = "$name time-lapse ${now.day}.mp4",
                clip = null,
                canEdit = fullControl,
                onChanged = { reload++ },
                onBack = { playing = null },
            )
            return
        }
        null -> Unit
    }

    BackHandler(onBack = onBack)
    val dayStartMs = remember(day) { dayStart(day) }
    if (askPassphrase) {
        PassphraseDialog(app, cameraId, beacon?.config, onDone = { askPassphrase = false; reload++ }, onDismiss = { askPassphrase = false })
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text("Recordings", style = MaterialTheme.typography.titleLarge)
                Text(name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { reload++ }) { Icon(Icons.Rounded.Refresh, contentDescription = "Refresh") }
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            days.forEach { option ->
                FilterChip(selected = option.key == day, onClick = { day = option.key }, label = { Text(option.label) })
            }
        }

        val loaded = (state as? DayState.Loaded)?.recordings
        val shown = remember(loaded, filter) { loaded?.clips?.filter { filter.matches(it) }.orEmpty() }

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "strip") {
                DayStrip(
                    clips = loaded?.clips.orEmpty(),
                    dayStartMs = dayStartMs,
                    isToday = day == days.first().key,
                    onTap = { fraction ->
                        Recordings.nearest(loaded?.clips.orEmpty(), fraction, dayStartMs)?.let { playing = Playing.Event(it) }
                    },
                )
            }

            when (val current = state) {
                DayState.Loading -> item(key = "loading") {
                    Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(strokeWidth = 3.dp, modifier = Modifier.size(32.dp))
                    }
                }

                is DayState.Failed -> item(key = "failed") {
                    Text(current.message, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 24.dp))
                }

                is DayState.Loaded -> {
                    val recordings = current.recordings
                    if (recordings.anyEncrypted) {
                        item(key = "passphrase") {
                            VigilCard(Modifier.fillMaxWidth(), onClick = { askPassphrase = true }, contentPadding = PaddingValues(16.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Rounded.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(14.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            if (hasPassphrase) "These recordings are encrypted" else "Enter the passphrase to play these",
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                        Text(
                                            if (hasPassphrase) "This phone has the passphrase. Tap to change it." else "They were encrypted on the camera phone. Tap to type the passphrase set there.",
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    recordings.timelapseId?.let { filmId ->
                        item(key = "film") {
                            FilmCard(Recordings.size(recordings.timelapseBytes)) {
                                playing = Playing.Film(recordings.day, filmId, recordings.timelapseEncrypted)
                            }
                        }
                    }
                    if (recordings.clips.isNotEmpty()) {
                        item(key = "filters") {
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ClipFilter.entries.forEach { option ->
                                    FilterChip(selected = option == filter, onClick = { filter = option }, label = { Text(option.label) })
                                }
                            }
                        }
                    }
                    if (shown.isEmpty()) {
                        item(key = "empty") {
                            Text(
                                when {
                                    recordings.clips.isNotEmpty() -> "Nothing of that kind on this day."
                                    recordings.timelapseId != null -> "No events were recorded on this day."
                                    day == days.first().key -> "Nothing recorded yet today. Clips appear here a minute or so after an event ends."
                                    else -> "Nothing was recorded on this day."
                                },
                                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 24.dp),
                            )
                        }
                    }
                    items(shown, key = { it.eventId }) { clip ->
                        ClipRow(app, cameraId, clip, hasPassphrase) { playing = Playing.Event(clip) }
                    }
                }
            }
        }
    }
}

/** Asks for the passphrase that was set on the camera phone, and checks it where that is possible. */
@Composable
private fun PassphraseDialog(app: VigilApp, cameraId: String, config: CameraConfig?, onDone: () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Passphrase") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Type the passphrase that was set on the camera phone. It is kept on this phone only.", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = text, onValueChange = { text = it.take(100); wrong = false }, singleLine = true, isError = wrong,
                    supportingText = if (wrong) ({ Text("That is not this camera's passphrase") }) else null,
                    visualTransformation = PasswordVisualTransformation(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = text.isNotEmpty() && !checking, onClick = {
                checking = true
                scope.launch {
                    val right = runCatching { app.library.checkPassphrase(config, text) }.getOrNull()
                    checking = false
                    // When it cannot be checked yet, it is saved and put to the test by the first recording played.
                    if (right == false) wrong = true else {
                        app.library.savePassphrase(cameraId, text)
                        onDone()
                    }
                }
            }) { Text(if (checking) "Checking…" else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The 24 hours of the chosen day, with a mark wherever something was recorded. Tap a mark to play it. */
@Composable
private fun DayStrip(clips: List<Clip>, dayStartMs: Long, isToday: Boolean, onTap: (Float) -> Unit) {
    val extras = LocalVigilExtras.current
    val track = MaterialTheme.colorScheme.surfaceContainerHigh
    val tick = MaterialTheme.colorScheme.outlineVariant
    val nowLine = MaterialTheme.colorScheme.onSurface
    val person = MaterialTheme.colorScheme.primary
    val other = MaterialTheme.colorScheme.onSurfaceVariant
    val nowFraction = if (isToday) Recordings.fraction(System.currentTimeMillis(), dayStartMs) else null

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
                .pointerInput(clips, dayStartMs) { detectTapGestures { onTap(it.x / size.width) } },
        ) {
            drawRoundRect(track, cornerRadius = CornerRadius(14.dp.toPx()))
            for (hour in 1..23) {
                val x = size.width * hour / 24f
                val tall = hour % 6 == 0
                drawLine(tick, Offset(x, if (tall) 0f else size.height * 0.72f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
            }
            val minWidth = 3.dp.toPx()
            clips.forEach { clip ->
                val x = size.width * Recordings.fraction(clip.startMs, dayStartMs)
                val w = (size.width * clip.durationMs / Recordings.DAY_MS).coerceAtLeast(minWidth)
                val colour = when {
                    clip.headline.group == EventType.Group.TAMPER -> extras.recording
                    clip.headline.isSound -> extras.warning
                    clip.headline == EventType.PERSON || clip.headline == EventType.LINGER -> person
                    clip.headline == EventType.VEHICLE -> Color(0xFF8FB8FF)
                    else -> other
                }
                drawRoundRect(
                    colour, topLeft = Offset(x.coerceAtMost(size.width - w), size.height * 0.16f),
                    size = Size(w, size.height * 0.68f), cornerRadius = CornerRadius(1.5.dp.toPx()),
                )
            }
            nowFraction?.let { f ->
                val x = size.width * f
                drawLine(nowLine, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf("00:00", "06:00", "12:00", "18:00", "24:00").forEach {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun FilmCard(size: String, onPlay: () -> Unit) {
    VigilCard(Modifier.fillMaxWidth(), onClick = onPlay, contentPadding = PaddingValues(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Timelapse, contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text("The day in a minute", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Time-lapse of the whole day" + if (size.isNotEmpty()) "  ·  $size" else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(Icons.Rounded.PlayArrow, contentDescription = "Play", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ClipRow(app: VigilApp, cameraId: String, clip: Clip, hasPassphrase: Boolean, onPlay: () -> Unit) {
    val thumb by produceState<Bitmap?>(null, clip.thumbId, hasPassphrase) {
        value = clip.thumbId?.takeIf { !clip.encrypted || hasPassphrase }
            ?.let { id -> runCatching { app.library.thumb(cameraId, id, clip.encrypted) }.getOrNull() }
    }
    VigilCard(Modifier.fillMaxWidth(), onClick = onPlay, contentPadding = PaddingValues(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(width = 104.dp, height = 64.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                val picture = thumb
                if (picture != null) {
                    Image(picture.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Icon(Icons.Rounded.Videocam, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(clip.headline.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    CLOCK.format(Date(clip.startMs)) + "  ·  " + Recordings.duration(clip.durationMs),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val also = clip.types.filter { it != clip.headline && it != EventType.MOTION }
                if (clip.note != null) {
                    Text(
                        clip.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                } else if (also.isNotEmpty()) {
                    Text(
                        "Also: " + also.joinToString(", ") { it.label.lowercase(Locale.UK) },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (clip.starred) {
                Icon(Icons.Rounded.Star, contentDescription = "Starred", tint = LocalVigilExtras.current.warning, modifier = Modifier.padding(end = 6.dp).size(20.dp))
            }
        }
    }
}

private data class DayOption(val key: String, val label: String)

/** Today back to the oldest day recordings are kept for. */
private fun recentDays(count: Int): List<DayOption> {
    val calendar = Calendar.getInstance()
    return (0 until count).map { back ->
        val date = calendar.time
        val option = DayOption(
            DAY_KEY.format(date),
            when (back) {
                0 -> "Today"
                1 -> "Yesterday"
                else -> DAY_CHIP.format(date)
            },
        )
        calendar.add(Calendar.DAY_OF_YEAR, -1)
        option
    }
}

private fun dayStart(day: String): Long =
    runCatching { DAY_KEY.parse(day)?.time }.getOrNull() ?: System.currentTimeMillis()

private val DAY_KEY = SimpleDateFormat("yyyy-MM-dd", Locale.UK)
private val DAY_CHIP = SimpleDateFormat("EEE d MMM", Locale.UK)
private val DAY_LONG = SimpleDateFormat("EEE d MMM", Locale.UK)
private val CLOCK = SimpleDateFormat("HH:mm", Locale.UK)
private val CLOCK_SECONDS = SimpleDateFormat("HH:mm:ss", Locale.UK)
private val FILE_STAMP = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.UK)
