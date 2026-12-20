// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.detect

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.audio.audioclassifier.AudioClassifier
import com.google.mediapipe.tasks.components.containers.AudioData
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import uk.jj.vigil.camera.encode.AudioCapture
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.NormRect
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** A recognised object and where it is in the picture. */
data class FoundObject(val type: EventType, val score: Float, val box: NormRect)

/**
 * Recognises people, pets and vehicles in a still frame. Runs entirely on the phone.
 * Not thread safe: call from the analysis thread only.
 */
class ObjectFinder(context: Context) {

    private val detector: ObjectDetector? = try {
        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
            .setRunningMode(RunningMode.IMAGE)
            .setScoreThreshold(0.38f)
            .setMaxResults(8)
            .build()
        ObjectDetector.createFromOptions(context, options)
    } catch (t: Throwable) {
        Log.e(TAG, "Object recogniser unavailable", t)
        null
    }

    val available: Boolean get() = detector != null

    fun find(bitmap: Bitmap): List<FoundObject> {
        val active = detector ?: return emptyList()
        return try {
            val result = active.detect(BitmapImageBuilder(bitmap).build())
            val w = bitmap.width.toFloat()
            val h = bitmap.height.toFloat()
            result.detections().mapNotNull { detection ->
                val category = detection.categories().firstOrNull() ?: return@mapNotNull null
                val type = typeFor(category.categoryName()) ?: return@mapNotNull null
                val b = detection.boundingBox()
                FoundObject(type, category.score(), NormRect(b.left / w, b.top / h, b.right / w, b.bottom / h).normalised())
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Object recognition failed", t)
            emptyList()
        }
    }

    fun close() {
        runCatching { detector?.close() }
    }

    companion object {
        private const val TAG = "VigilObjects"
        private const val MODEL = "efficientdet_lite0.tflite"

        /** Maps the model's label to one of Vigil's three object types. */
        fun typeFor(label: String?): EventType? = when (label?.lowercase()) {
            "person" -> EventType.PERSON
            "cat", "dog", "bird", "horse", "sheep", "cow" -> EventType.PET
            "car", "truck", "bus", "motorcycle", "bicycle" -> EventType.VEHICLE
            else -> null
        }
    }
}

/**
 * Listens for specific sounds (alarms, breaking glass, crying, barking, shouting). The microphone
 * thread hands in raw audio; each second of sound is classified on a separate thread and never
 * leaves the phone.
 */
class SoundListener(
    context: Context,
    private val enabled: () -> Set<EventType>,
    private val onSounds: (Set<EventType>) -> Unit,
) {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "vigil-sound") }
    private val busy = AtomicBoolean(false)
    private val window = FloatArray(WINDOW)
    private var filled = 0
    private val vote = SoundVote()

    private val classifier: AudioClassifier? = try {
        val options = AudioClassifier.AudioClassifierOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
            .setRunningMode(com.google.mediapipe.tasks.audio.core.RunningMode.AUDIO_CLIPS)
            .setMaxResults(12)
            .setScoreThreshold(0.15f)
            .build()
        AudioClassifier.createFromOptions(context, options)
    } catch (t: Throwable) {
        Log.e(TAG, "Sound recogniser unavailable", t)
        null
    }

    private val format = AudioData.AudioDataFormat.builder()
        .setNumOfChannels(1)
        .setSampleRate(AudioCapture.SAMPLE_RATE.toFloat())
        .build()

    val available: Boolean get() = classifier != null

    /** Called on the microphone thread with 16-bit samples. */
    fun onPcm(samples: ShortArray, count: Int) {
        if (classifier == null || enabled().isEmpty()) return
        var i = 0
        while (i < count) {
            val take = minOf(count - i, WINDOW - filled)
            for (k in 0 until take) window[filled + k] = samples[i + k] / 32768f
            filled += take
            i += take
            if (filled == WINDOW) {
                filled = 0
                // If the last window is still being classified, skip this one rather than queue up.
                if (busy.compareAndSet(false, true)) {
                    val copy = window.copyOf()
                    try {
                        worker.execute { classify(copy) }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        busy.set(false)
                    }
                }
            }
        }
    }

    private fun classify(samples: FloatArray) {
        try {
            val active = classifier ?: return
            val data = AudioData.create(format, samples.size)
            data.load(samples)
            val result = active.classify(data)
            val scores = HashMap<String, Float>()
            for (r in result.classificationResults()) {
                for (c in r.classifications()) {
                    for (category in c.categories()) {
                        val name = category.categoryName() ?: continue
                        scores[name] = maxOf(scores[name] ?: 0f, category.score())
                    }
                }
            }
            val confirmed = vote.onWindow(scores, enabled())
            if (confirmed.isNotEmpty()) onSounds(confirmed)
        } catch (t: Throwable) {
            Log.w(TAG, "Sound classification failed", t)
        } finally {
            busy.set(false)
        }
    }

    fun close() {
        worker.shutdown()
        runCatching { worker.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS) }
        runCatching { classifier?.close() }
    }

    private companion object {
        const val TAG = "VigilSound"
        const val MODEL = "yamnet.tflite"
        /** 0.975 s at 16 kHz: the window length the sound model was trained on. */
        const val WINDOW = 15_600
    }
}
