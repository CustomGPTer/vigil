// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.jj.vigil.ui.components.PrimaryButton
import uk.jj.vigil.ui.components.QuietButton
import java.io.File

private const val MAX_SECONDS = 12

/**
 * Records a short warning in the user's own voice, lets them hear it back, and hands the file on.
 * @param onUse receives the recording; returns true once it has been saved or sent
 */
@Composable
fun VoiceRecorderDialog(onUse: suspend (File) -> Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = remember { File(context.cacheDir, "warning-draft.m4a") }
    var recorder by remember { mutableStateOf<MediaRecorder?>(null) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var seconds by remember { mutableIntStateOf(0) }
    var recorded by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun stopRecording() {
        val active = recorder ?: return
        recorder = null
        // Stopping straight after starting throws; that simply means nothing was recorded.
        recorded = runCatching { active.stop() }.isSuccess && file.length() > 0
        runCatching { active.release() }
        if (!recorded) problem = "Nothing was recorded. Hold the phone close and try again."
    }

    fun startRecording() {
        problem = null
        recorded = false
        runCatching { player?.release() }
        player = null
        try {
            @Suppress("DEPRECATION")
            val fresh = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
            fresh.setAudioSource(MediaRecorder.AudioSource.MIC)
            fresh.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            fresh.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            fresh.setAudioChannels(1)
            fresh.setAudioSamplingRate(44_100)
            fresh.setAudioEncodingBitRate(64_000)
            fresh.setOutputFile(file.absolutePath)
            fresh.prepare()
            fresh.start()
            seconds = 0
            recorder = fresh
        } catch (t: Throwable) {
            problem = "The microphone is busy. If this phone is the camera, stop watching first, or record the warning from your viewer phone."
        }
    }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording() else problem = "Vigil needs the microphone to record your warning."
    }

    // Count the seconds, and stop by itself at the limit.
    LaunchedEffect(recorder) {
        while (recorder != null) {
            delay(1_000)
            seconds++
            if (seconds >= MAX_SECONDS) stopRecording()
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            runCatching { player?.release() }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!sending) onDismiss() },
        title = { Text("Record your own warning") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(
                    "Say what you want an intruder to hear, up to $MAX_SECONDS seconds. The camera plays it at full volume in place of the built-in voice.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (recorder != null) {
                    PrimaryButton("Stop  ·  ${seconds}s", { stopRecording() }, Modifier.fillMaxWidth(), icon = Icons.Rounded.Stop, danger = true)
                } else {
                    PrimaryButton(
                        if (recorded) "Record again" else "Record", icon = Icons.Rounded.FiberManualRecord, modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                            if (allowed) startRecording() else askMic.launch(Manifest.permission.RECORD_AUDIO)
                        },
                    )
                }
                if (recorded && recorder == null) {
                    Row(Modifier.fillMaxWidth()) {
                        QuietButton("Hear it back", icon = Icons.Rounded.PlayArrow, modifier = Modifier.fillMaxWidth(), onClick = {
                            runCatching { player?.release() }
                            player = runCatching {
                                MediaPlayer().apply {
                                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                                    setDataSource(file.absolutePath)
                                    prepare()
                                    start()
                                }
                            }.getOrNull()
                        })
                    }
                }
                problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = recorded && recorder == null && !sending, onClick = {
                sending = true
                problem = null
                scope.launch {
                    val done = runCatching { onUse(file) }.getOrDefault(false)
                    sending = false
                    if (done) onDismiss() else problem = "The recording could not be sent to the camera. Check your connection and try again."
                }
            }) { Text(if (sending) "Sending…" else "Use this") }
        },
        dismissButton = { TextButton(enabled = !sending, onClick = onDismiss) { Text("Cancel") } },
    )
}
