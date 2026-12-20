// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.viewer

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.view.WindowManager
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.jj.vigil.VigilApp
import uk.jj.vigil.core.Clip
import uk.jj.vigil.core.WrongPassphraseException
import uk.jj.vigil.drive.DriveException
import uk.jj.vigil.drive.NeedsPassphraseException
import uk.jj.vigil.drive.NotSignedInException
import java.io.File

/**
 * Plays one recording. The file is fetched from Drive first (and kept for a while), so playback is
 * smooth and can be scrubbed freely whatever the connection.
 *
 * @param clip the event being played, for starring and deleting; null for a time-lapse
 * @param canEdit false on a view-only phone, which may watch and share but not star or delete
 * @param onChanged called after the recording was starred, un-starred or deleted
 */
@Composable
fun PlayerScreen(
    app: VigilApp,
    title: String,
    subtitle: String,
    cameraId: String,
    fileId: String,
    encrypted: Boolean,
    shareName: String,
    clip: Clip?,
    canEdit: Boolean,
    onChanged: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onBack)
    KeepAwake()

    var file by remember(fileId) { mutableStateOf<File?>(null) }
    var progress by remember(fileId) { mutableFloatStateOf(0f) }
    var problem by remember(fileId) { mutableStateOf<String?>(null) }
    var attempt by remember(fileId) { mutableIntStateOf(0) }
    LaunchedEffect(fileId, attempt) {
        problem = null
        try {
            file = app.library.fetch(cameraId, fileId, encrypted) { progress = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NeedsPassphraseException) {
            problem = "This recording is encrypted. Go back and enter the camera's passphrase first."
        } catch (e: WrongPassphraseException) {
            problem = "The passphrase saved on this phone does not open this recording. Go back and enter it again."
        } catch (e: NotSignedInException) {
            problem = "Sign in to Google on the home screen to play recordings."
        } catch (e: DriveException) {
            problem = if (e.notFound) "This recording is no longer in Drive." else "The recording could not be fetched. Try again."
        } catch (e: Exception) {
            problem = "The recording could not be fetched. Check your connection and try again."
        }
    }

    var view by remember { mutableStateOf<VideoView?>(null) }
    var playing by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    var durationMs by remember { mutableIntStateOf(0) }
    var positionMs by remember { mutableIntStateOf(0) }
    var scrubbing by remember { mutableStateOf<Float?>(null) }
    var controls by remember { mutableStateOf(true) }
    var starred by remember(fileId) { mutableStateOf(clip?.starred == true) }
    var confirmDelete by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }

    // Follow the playhead while playing.
    LaunchedEffect(playing, view) {
        while (playing) {
            view?.let { if (scrubbing == null) positionMs = it.currentPosition }
            delay(200)
        }
    }
    // Hide the controls a few seconds into playback; any tap brings them back.
    LaunchedEffect(playing, controls) {
        if (playing && controls) {
            delay(3_500)
            controls = false
        }
    }
    LaunchedEffect(note) {
        if (note != null) {
            delay(4_000)
            note = null
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { controls = !controls },
    ) {
        val ready = file
        when {
            problem != null -> Column(
                Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(problem.orEmpty(), style = MaterialTheme.typography.bodyLarge, color = Color.White)
                TextButton(onClick = { attempt++ }) { Text("Try again") }
            }

            ready == null -> Column(
                Modifier.align(Alignment.Center).padding(48.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (progress > 0f) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    Text("Fetching from Drive  ·  ${(progress * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium, color = Color.White)
                } else {
                    CircularProgressIndicator(strokeWidth = 3.dp, color = Color.White, modifier = Modifier.size(36.dp))
                    Text("Fetching from Drive", style = MaterialTheme.typography.bodyMedium, color = Color.White)
                }
            }

            else -> AndroidView(
                modifier = Modifier.align(Alignment.Center),
                factory = { viewContext ->
                    VideoView(viewContext).apply {
                        setOnPreparedListener { player ->
                            durationMs = player.duration.coerceAtLeast(0)
                            start()
                            playing = true
                            finished = false
                        }
                        setOnCompletionListener {
                            playing = false
                            finished = true
                            positionMs = durationMs
                            controls = true
                        }
                        setOnErrorListener { _, _, _ ->
                            playing = false
                            problem = "This phone could not play the recording. Share it to open it in another app."
                            true
                        }
                        setVideoPath(ready.absolutePath)
                        view = this
                    }
                },
                onRelease = {
                    it.stopPlayback()
                    view = null
                },
            )
        }

        // Top bar: always there, so there is always a way back.
        Box(Modifier.fillMaxWidth().height(120.dp).background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))))
        Row(Modifier.safeDrawingPadding().fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val white = IconButtonDefaults.iconButtonColors(contentColor = Color.White, disabledContentColor = Color(0x66FFFFFF))
            IconButton(onClick = onBack, colors = white) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Color(0xCCFFFFFF), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (clip != null && canEdit) {
                IconButton(colors = white, onClick = {
                    val next = !starred
                    starred = next
                    scope.launch {
                        val saved = runCatching { app.library.setStarred(clip, next) }.isSuccess
                        if (saved) {
                            note = if (next) "Starred. It will not be cleared automatically" else "Star removed"
                            onChanged()
                        } else {
                            starred = !next
                            note = "Could not change the star. Check your connection"
                        }
                    }
                }) {
                    Icon(if (starred) Icons.Rounded.Star else Icons.Rounded.StarBorder, contentDescription = if (starred) "Remove star" else "Star to keep")
                }
            }
            IconButton(colors = white, enabled = ready != null, onClick = {
                val source = ready ?: return@IconButton
                scope.launch {
                    val shared = runCatching { share(context, app.library.copyForSharing(source, shareName)) }.isSuccess
                    if (!shared) note = "Could not share the recording"
                }
            }) { Icon(Icons.Rounded.Share, contentDescription = "Share") }
            if (clip != null && canEdit) {
                IconButton(colors = white, onClick = { confirmDelete = true }) { Icon(Icons.Rounded.Delete, contentDescription = "Delete") }
            }
        }

        if (ready != null && problem == null && controls) {
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Color.White, modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 8.dp)) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .clickable {
                                val player = view ?: return@clickable
                                when {
                                    finished -> {
                                        player.seekTo(0)
                                        player.start()
                                        finished = false
                                        playing = true
                                    }
                                    playing -> {
                                        player.pause()
                                        playing = false
                                    }
                                    else -> {
                                        player.start()
                                        playing = true
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            when {
                                finished -> Icons.Rounded.Replay
                                playing -> Icons.Rounded.Pause
                                else -> Icons.Rounded.PlayArrow
                            },
                            contentDescription = if (playing) "Pause" else "Play",
                            tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(28.dp),
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(clock(scrubbing?.toInt() ?: positionMs), style = MaterialTheme.typography.labelLarge, color = Color.White)
                    Slider(
                        value = scrubbing ?: positionMs.toFloat(),
                        onValueChange = { scrubbing = it },
                        onValueChangeFinished = {
                            scrubbing?.let { target ->
                                view?.seekTo(target.toInt())
                                positionMs = target.toInt()
                                if (finished && target < durationMs) finished = false
                            }
                            scrubbing = null
                        },
                        valueRange = 0f..durationMs.coerceAtLeast(1).toFloat(),
                        colors = SliderDefaults.colors(inactiveTrackColor = Color(0x55FFFFFF)),
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                    )
                    Text(clock(durationMs), style = MaterialTheme.typography.labelLarge, color = Color.White)
                }
            }
        } else if (note != null) {
            Text(
                note.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = Color.White,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(24.dp),
            )
        }
    }

    if (confirmDelete && clip != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this recording?") },
            text = { Text("It is removed from your Google Drive and cannot be played here again. Drive keeps it in its bin for 30 days.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch {
                        val deleted = runCatching { app.library.delete(clip) }.isSuccess
                        if (deleted) {
                            onChanged()
                            onBack()
                        } else {
                            note = "Could not delete the recording. Check your connection"
                        }
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

private fun share(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("video/mp4")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri(file.name, uri)
    context.startActivity(Intent.createChooser(send, "Share recording").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun clock(ms: Int): String {
    val seconds = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

@Composable
private fun KeepAwake() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(Unit) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}
