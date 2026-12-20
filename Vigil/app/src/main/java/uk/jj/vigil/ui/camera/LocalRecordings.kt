// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.camera

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.view.WindowManager
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.vigil.VigilApp
import uk.jj.vigil.core.EventRecord
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.LocalFootage
import uk.jj.vigil.core.RollingFile
import uk.jj.vigil.ui.components.VigilCard
import java.io.File
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

/** Something to play, and what to call it. */
private data class PlayItem(val path: String, val title: String, val subtitle: String, val shareName: String)

/** A run of things to play one after another, and where to begin. */
private data class Playlist(val items: List<PlayItem>, val start: Int, val stepWord: String?)

private data class LocalClip(val record: EventRecord, val sizeBytes: Long)

/**
 * What is stored on the camera phone itself: the event clips that are still here, and the non-stop
 * recording. Both play straight from the phone, with no need for Drive or a connection.
 */
@Composable
fun LocalRecordingsScreen(app: VigilApp, rollingOn: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    var playlist by remember { mutableStateOf<Playlist?>(null) }
    playlist?.let { list ->
        LocalPlayer(app, list, onBack = { playlist = null })
        return
    }
    BackHandler(onBack = onBack)

    var tab by rememberSaveable { mutableIntStateOf(0) }
    val events by app.eventStore.events.collectAsStateWithLifecycle()

    // Only clips whose file is still on this phone can be played here.
    val clips by produceState<List<LocalClip>?>(null, events) {
        value = withContext(Dispatchers.IO) {
            events.mapNotNull { record ->
                val size = app.eventStore.clipFile(record.clipFile).length()
                if (size > 0) LocalClip(record, size) else null
            }
        }
    }
    // Looked at again every half minute, because a new file is finished every minute while watching.
    val rolling by produceState<List<RollingFile>?>(null) {
        while (true) {
            value = withContext(Dispatchers.IO) { scanRolling(context) }
            delay(30_000)
        }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Text(
                "On this phone", style = MaterialTheme.typography.titleLarge, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 4.dp),
            )
        }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = tab == 0, onClick = { tab = 0 }, label = { Text("Clips") })
            FilterChip(selected = tab == 1, onClick = { tab = 1 }, label = { Text("Non-stop recording") })
        }
        Spacer(Modifier.height(8.dp))
        if (tab == 0) {
            ClipsList(app, clips) { clip ->
                val record = clip.record
                val label = EventType.headline(record.types).label
                playlist = Playlist(
                    listOf(
                        PlayItem(
                            app.eventStore.clipFile(record.clipFile).absolutePath, label,
                            DAY_TIME.format(Date(record.startMs)), "Vigil ${FILE_STAMP.format(Date(record.startMs))} $label.mp4",
                        ),
                    ),
                    start = 0, stepWord = null,
                )
            }
        } else {
            RollingList(rolling, rollingOn) { day, start ->
                playlist = Playlist(
                    day.map { PlayItem(it.path, LocalFootage.dayLabel(it.day, LocalDate.now()), it.time, "Vigil ${it.day} ${it.time.replace(':', '.')}.mp4") },
                    start = start, stepWord = "min",
                )
            }
        }
    }
}

@Composable
private fun ClipsList(app: VigilApp, clips: List<LocalClip>?, onPlay: (LocalClip) -> Unit) {
    when {
        clips == null -> Unit
        clips.isEmpty() -> EmptyNote(
            "No clips on this phone",
            "A clip appears here as soon as the camera records one. Once a clip is safely in Drive, this phone's copy is removed when the space is needed.",
        )
        else -> LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(clips, key = { it.record.id }) { clip ->
                val record = clip.record
                VigilCard(Modifier.fillMaxWidth(), onClick = { onPlay(clip) }, contentPadding = PaddingValues(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Thumb(record.thumbFile?.let { app.eventStore.clipFile(it) })
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                EventType.headline(record.types).label, style = MaterialTheme.typography.titleSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                DAY_TIME.format(Date(record.startMs)), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                LocalFootage.lengthText(record.durationMs) + "  ·  " + LocalFootage.sizeText(clip.sizeBytes) + "  ·  " +
                                    if (record.uploaded) "In Drive" else "Waiting to upload",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Icon(
                            if (record.uploaded) Icons.Rounded.CloudDone else Icons.Rounded.CloudQueue, contentDescription = null,
                            tint = if (record.uploaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RollingList(files: List<RollingFile>?, rollingOn: Boolean, onPlay: (day: List<RollingFile>, start: Int) -> Unit) {
    when {
        files == null -> Unit
        files.isEmpty() -> if (rollingOn) {
            EmptyNote(
                "Nothing recorded yet",
                "The non-stop recording runs while the camera is watching. The first minute appears here about a minute after it starts.",
            )
        } else {
            EmptyNote(
                "The non-stop recording is switched off",
                "Turn it on in this camera's settings, under Recording. It is kept on this phone only and never sent to Drive.",
            )
        }
        else -> {
            val days = remember(files) { files.map { it.day }.distinct().sortedDescending() }
            var chosen by rememberSaveable { mutableStateOf(days.first()) }
            val day = if (chosen in days) chosen else days.first()
            val dayFiles = remember(files, day) { files.filter { it.day == day } }
            val hours = remember(dayFiles) { LocalFootage.byHour(dayFiles) }
            val today = remember { LocalDate.now() }

            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                days.forEach { name ->
                    FilterChip(selected = name == day, onClick = { chosen = name }, label = { Text(LocalFootage.dayLabel(name, today)) })
                }
            }
            Spacer(Modifier.height(8.dp))
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(hours, key = { it.first }) { (hour, inHour) ->
                    VigilCard(
                        Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        onClick = { onPlay(dayFiles, dayFiles.indexOf(inHour.first()).coerceAtLeast(0)) },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(hour, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "From ${inHour.first().time.take(5)}  ·  " +
                                        (if (inHour.size == 1) "1 minute" else "${inHour.size} minutes") + "  ·  " +
                                        LocalFootage.sizeText(inHour.sumOf { it.sizeBytes }),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyNote(title: String, body: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 40.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Thumb(file: File?) {
    val image by produceState<ImageBitmap?>(null, file?.path) {
        value = withContext(Dispatchers.IO) {
            file?.takeIf { it.exists() }?.let {
                // A quarter of the size is plenty for a small picture in a list.
                val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                runCatching { BitmapFactory.decodeFile(it.absolutePath, options)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    Box(
        Modifier
            .size(width = 84.dp, height = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        val ready = image
        if (ready != null) {
            Image(ready, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(Icons.Rounded.Videocam, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Every finished file of the non-stop recording on this phone. */
private fun scanRolling(context: Context): List<RollingFile> {
    val root = File(context.getExternalFilesDir(null) ?: context.filesDir, "rolling")
    val found = ArrayList<RollingFile>()
    root.listFiles()?.forEach { dayDir ->
        if (!dayDir.isDirectory || !LocalFootage.isDay(dayDir.name)) return@forEach
        dayDir.listFiles()?.forEach { file ->
            val time = LocalFootage.timeOf(file.name) ?: return@forEach
            found += RollingFile(dayDir.name, time, file.absolutePath, file.length(), file.lastModified())
        }
    }
    return LocalFootage.playable(found, System.currentTimeMillis())
}

/**
 * Plays files that are on this phone. With more than one in the list it carries straight on into the
 * next, which is how an hour of one-minute files plays as one recording.
 */
@Composable
private fun LocalPlayer(app: VigilApp, list: Playlist, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onBack)
    KeepAwake()

    var index by remember { mutableIntStateOf(list.start.coerceIn(0, list.items.lastIndex)) }
    val item = list.items[index]
    var view by remember { mutableStateOf<VideoView?>(null) }
    var playing by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    var durationMs by remember { mutableIntStateOf(0) }
    var positionMs by remember { mutableIntStateOf(0) }
    var scrubbing by remember { mutableStateOf<Float?>(null) }
    var controls by remember { mutableStateOf(true) }
    var problem by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }

    // Load the chosen file whenever it changes.
    LaunchedEffect(index, view) {
        val player = view ?: return@LaunchedEffect
        problem = null
        finished = false
        positionMs = 0
        durationMs = 0
        if (File(item.path).length() > 0) player.setVideoPath(item.path) else problem = "This recording is no longer on the phone."
    }
    LaunchedEffect(playing, view) {
        while (playing) {
            view?.let { if (scrubbing == null) positionMs = it.currentPosition }
            delay(200)
        }
    }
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
        AndroidView(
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
                        if (index < list.items.lastIndex) {
                            index++
                        } else {
                            playing = false
                            finished = true
                            positionMs = durationMs
                            controls = true
                        }
                    }
                    setOnErrorListener { _, _, _ ->
                        playing = false
                        controls = true
                        problem = "This phone could not play that recording."
                        true
                    }
                    view = this
                }
            },
            onRelease = {
                it.stopPlayback()
                view = null
            },
        )

        problem?.let { words ->
            Column(
                Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(words, style = MaterialTheme.typography.bodyLarge, color = Color.White)
                if (index < list.items.lastIndex) TextButton(onClick = { index++ }) { Text("Play the next one") }
            }
        }

        Box(Modifier.fillMaxWidth().height(120.dp).background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))))
        Row(Modifier.safeDrawingPadding().fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val white = IconButtonDefaults.iconButtonColors(contentColor = Color.White, disabledContentColor = Color(0x66FFFFFF))
            IconButton(onClick = onBack, colors = white) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(item.title, style = MaterialTheme.typography.titleMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = Color(0xCCFFFFFF), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(colors = white, onClick = {
                val source = File(item.path)
                val name = item.shareName
                scope.launch {
                    val shared = runCatching { share(context, app.library.copyForSharing(source, name)) }.isSuccess
                    if (!shared) note = "Could not share the recording"
                }
            }) { Icon(Icons.Rounded.Share, contentDescription = "Share") }
        }

        if (controls) {
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                note?.let {
                    Text(
                        it, style = MaterialTheme.typography.bodyMedium, color = Color.White,
                        modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 8.dp),
                    )
                }
                val word = list.stepWord
                if (word != null && list.items.size > 1) {
                    // Jump about within the day: a file is one minute.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        listOf(-10, -1, 1, 10).forEach { by ->
                            val target = LocalFootage.skip(index, by, list.items.size)
                            TextButton(onClick = { index = target }, enabled = target != index) {
                                Text((if (by > 0) "+$by" else "−${-by}") + " $word", color = if (target != index) Color.White else Color(0x66FFFFFF))
                            }
                        }
                    }
                }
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
                    Text(LocalFootage.lengthText((scrubbing?.toLong() ?: positionMs.toLong())), style = MaterialTheme.typography.labelLarge, color = Color.White)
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
                    Text(LocalFootage.lengthText(durationMs.toLong()), style = MaterialTheme.typography.labelLarge, color = Color.White)
                }
            }
        }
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

@Composable
private fun KeepAwake() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(Unit) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

private val DAY_TIME = SimpleDateFormat("EEE d MMM  ·  HH:mm:ss", Locale.UK)
private val FILE_STAMP = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.UK)
