// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.timelapse

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uk.jj.vigil.camera.CameraEngine
import uk.jj.vigil.camera.EngineHub
import uk.jj.vigil.core.Settings
import uk.jj.vigil.drive.Uploader
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

/**
 * The daily time-lapse. While the camera is watching it keeps one picture a minute; once a day is
 * over, that day's pictures become a one-minute film in the day's Drive folder and the pictures are
 * cleared. Pictures are kept on disk until then, so a restart or a flat battery loses nothing.
 */
class TimelapseMaker(
    context: Context,
    private val engine: CameraEngine,
    private val uploader: Uploader,
    private val settings: Settings,
) {
    private val root = File(context.getExternalFilesDir(null) ?: context.filesDir, "timelapse").apply { mkdirs() }
    private val framesRoot = File(root, "frames").apply { mkdirs() }
    private val filmsRoot = File(root, "films").apply { mkdirs() }

    /** Runs until cancelled. */
    suspend fun run() {
        var lastTidyMs = 0L
        while (coroutineContext.isActive) {
            try {
                val cfg = settings.currentCamera()
                val state = EngineHub.state.value
                // Nothing is kept while "pause when home" is in force.
                if (cfg.timelapse && state.running && !state.paused) takePicture()

                val now = System.currentTimeMillis()
                if (now - lastTidyMs >= TIDY_EVERY_MS) {
                    lastTidyMs = now
                    finishOldDays(makeFilms = cfg.timelapse)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Time-lapse pass failed", e)
            }
            delay(TimelapsePlan.INTERVAL_MS)
        }
    }

    private suspend fun takePicture() {
        val picture = withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine<Bitmap?> { waiting ->
                engine.captureFrame(MAX_SIDE) { result -> if (waiting.isActive) waiting.resume(result) else result?.recycle() }
            }
        } ?: return
        withContext(Dispatchers.IO) {
            try {
                val now = Date()
                val dir = File(framesRoot, DAY.format(now)).apply { mkdirs() }
                val target = File(dir, TIME.format(now) + ".jpg")
                val partial = File(dir, target.name + ".part")
                partial.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
                if (!partial.renameTo(target)) partial.delete()
            } finally {
                picture.recycle()
            }
        }
    }

    /** Makes and sends the film for every day that is over, then clears that day's pictures. */
    private suspend fun finishOldDays(makeFilms: Boolean) = withContext(Dispatchers.IO) {
        val today = DAY.format(Date())
        val oldest = DAY.format(Date(System.currentTimeMillis() - TimelapsePlan.KEEP_FRAME_DAYS * DAY_MS))
        val days = framesRoot.list()?.toList().orEmpty()

        for (day in TimelapsePlan.finishedDays(days, today)) {
            if (!coroutineContext.isActive) return@withContext
            val dir = File(framesRoot, day)
            val frames = dir.listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.name }.orEmpty()
            val film = File(filmsRoot, "$day.mp4")

            if (!makeFilms || !TimelapsePlan.worthBuilding(frames.size) || day < oldest) {
                dir.deleteRecursively()
                film.delete()
                continue
            }
            val count = if (film.exists() && film.length() > 0) frames.size else {
                TimelapseEncoder.encode(frames, film, shouldStop = { !coroutineContext.isActive })
            }
            if (count == 0) continue // Could not be made this time; the pictures stay for another try.
            val sent = runCatching { uploader.uploadTimelapse(film, day, count) }.getOrDefault(false)
            if (sent) {
                dir.deleteRecursively()
                film.delete()
            }
        }
        // Films left behind for days whose pictures are already gone.
        filmsRoot.listFiles()?.forEach { f -> if (f.name.removeSuffix(".mp4") < oldest) f.delete() }
    }

    private companion object {
        const val TAG = "VigilTimelapse"
        const val MAX_SIDE = 1280
        const val JPEG_QUALITY = 72
        const val TIDY_EVERY_MS = 15L * 60 * 1000
        const val DAY_MS = 24L * 60 * 60 * 1000
        val DAY = SimpleDateFormat("yyyy-MM-dd", Locale.UK)
        val TIME = SimpleDateFormat("HHmmss", Locale.UK)
    }
}
