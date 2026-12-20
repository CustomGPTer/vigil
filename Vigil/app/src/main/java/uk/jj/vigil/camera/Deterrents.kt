// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera

import android.media.MediaPlayer
import java.io.File
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import uk.jj.vigil.core.DeterrentAction
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin

/**
 * What the camera phone can do to make its presence known: sound a siren, flash its torch, or speak.
 * Everything plays on the alarm channel at full volume so it is heard whatever the phone's media
 * volume was left at; the previous volume is put back afterwards.
 */
class Deterrents(context: Context, private val engine: CameraEngine) {

    private val app = context.applicationContext
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private val sirenOn = AtomicBoolean(false)
    private var sirenThread: Thread? = null

    private var speech: TextToSpeech? = null
    @Volatile private var speechReady = false

    private var loudUsers = 0
    private var savedVolume = -1

    val isSirenOn: Boolean get() = sirenOn.get()

    /** True when the user wants their own recording played instead of the built-in voice. */
    @Volatile var ownVoice = false
    private var playback: MediaPlayer? = null

    fun run(action: DeterrentAction, warningText: String) {
        when (action) {
            DeterrentAction.SIREN -> siren(true, AUTO_SIREN_MS)
            DeterrentAction.TORCH -> engine.flashTorch()
            DeterrentAction.VOICE -> warn(warningText)
        }
    }

    /** The camera's warning: the user's own recording if there is one, otherwise [fallbackText] spoken. */
    fun warn(fallbackText: String) {
        val recording = warningFile(app)
        if (!ownVoice || !recording.exists() || recording.length() == 0L || !play(recording)) speak(fallbackText)
    }

    /** Plays a recording through the loudspeaker at alarm volume. False if it could not be played. */
    private fun play(file: File): Boolean = synchronized(this) {
        runCatching { playback?.release() }
        playback = null
        try {
            val player = MediaPlayer()
            player.setAudioAttributes(alarmAttributes())
            player.setDataSource(file.absolutePath)
            player.prepare()
            loud()
            val finish = {
                runCatching { player.release() }
                synchronized(this) { if (playback === player) playback = null }
                quiet()
            }
            player.setOnCompletionListener { finish() }
            player.setOnErrorListener { _, _, _ -> finish(); true }
            player.start()
            playback = player
            true
        } catch (t: Throwable) {
            Log.w(TAG, "The recorded warning could not be played", t)
            false
        }
    }

    /** Starts or stops the siren. It always stops by itself after [durationMs]. */
    fun siren(on: Boolean, durationMs: Long = MANUAL_SIREN_MS) {
        if (!on) {
            sirenOn.set(false)
            return
        }
        if (!sirenOn.compareAndSet(false, true)) return
        sirenThread = Thread({ playSiren(durationMs) }, "vigil-siren").apply { start() }
    }

    /** Speaks through the loudspeaker. Used for warnings and for the viewer's quick phrases. */
    fun speak(text: String) {
        val phrase = text.trim().take(MAX_SPOKEN_CHARS)
        if (phrase.isEmpty()) return
        val ready = speech
        if (ready != null && speechReady) {
            say(ready, phrase)
            return
        }
        if (ready == null) {
            speech = TextToSpeech(app) { status ->
                val engineNow = speech
                if (status == TextToSpeech.SUCCESS && engineNow != null) {
                    engineNow.language = Locale.getDefault()
                    engineNow.setAudioAttributes(alarmAttributes())
                    engineNow.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) = quiet()
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) = quiet()
                    })
                    speechReady = true
                    say(engineNow, phrase)
                }
            }
        }
    }

    fun release() {
        sirenOn.set(false)
        runCatching { sirenThread?.join(600) }
        speech?.shutdown()
        speech = null
        runCatching { playback?.release() }
        playback = null
        main.removeCallbacksAndMessages(null)
        restoreVolume(force = true)
    }

    private fun say(tts: TextToSpeech, phrase: String) {
        loud()
        val result = tts.speak(phrase, TextToSpeech.QUEUE_ADD, null, "vigil-" + SystemClock.elapsedRealtime())
        if (result != TextToSpeech.SUCCESS) quiet()
    }

    private fun playSiren(durationMs: Long) {
        loud()
        var track: AudioTrack? = null
        try {
            val minBuffer = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            track = AudioTrack.Builder()
                .setAudioAttributes(alarmAttributes())
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer, SAMPLE_RATE))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            val chunk = ShortArray(SAMPLE_RATE / 10)
            var phase = 0.0
            var sample = 0L
            val end = SystemClock.elapsedRealtime() + durationMs
            while (sirenOn.get() && SystemClock.elapsedRealtime() < end) {
                for (i in chunk.indices) {
                    // A tone that sweeps up and down between 900 and 1900 Hz about three times a second.
                    val sweep = (sin(2 * PI * 3.0 * sample / SAMPLE_RATE) + 1) / 2
                    val frequency = 900 + 1000 * sweep
                    phase += 2 * PI * frequency / SAMPLE_RATE
                    chunk[i] = (sin(phase) * Short.MAX_VALUE * 0.9).toInt().toShort()
                    sample++
                }
                track.write(chunk, 0, chunk.size)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Siren failed", t)
        } finally {
            runCatching { track?.stop() }
            runCatching { track?.release() }
            sirenOn.set(false)
            quiet()
        }
    }

    private fun alarmAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /** Turns the alarm volume right up for as long as something is playing. */
    @Synchronized
    private fun loud() {
        if (loudUsers == 0) {
            savedVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }
        }
        loudUsers++
    }

    @Synchronized
    private fun quiet() {
        if (loudUsers > 0) loudUsers--
        if (loudUsers == 0) main.postDelayed({ restoreVolume(force = false) }, 800)
    }

    @Synchronized
    private fun restoreVolume(force: Boolean) {
        if ((loudUsers == 0 || force) && savedVolume >= 0) {
            runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, savedVolume, 0) }
            savedVolume = -1
            if (force) loudUsers = 0
        }
    }

    companion object {
        /** Where the user's own recorded warning is kept on the camera phone. */
        fun warningFile(context: android.content.Context): File = File(context.filesDir, "warning.m4a")

        private const val TAG = "VigilDeterrents"
        private const val SAMPLE_RATE = 22_050
        private const val MANUAL_SIREN_MS = 30_000L
        private const val AUTO_SIREN_MS = 15_000L
        private const val MAX_SPOKEN_CHARS = 200
    }
}
