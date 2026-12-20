// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.media.MediaFormat
import android.util.Range
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import uk.jj.vigil.camera.encode.EncodedSample
import uk.jj.vigil.camera.encode.EncoderSink
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uk.jj.vigil.camera.detect.AbsenceTracker
import uk.jj.vigil.camera.detect.LingerTracker
import uk.jj.vigil.camera.detect.MotionDetector
import uk.jj.vigil.camera.detect.ObjectFinder
import uk.jj.vigil.camera.detect.SoundListener
import uk.jj.vigil.camera.detect.StillnessTracker
import uk.jj.vigil.camera.detect.TripwireTracker
import uk.jj.vigil.camera.encode.AudioCapture
import uk.jj.vigil.camera.encode.VideoEncoder
import uk.jj.vigil.camera.gl.FramePipeline
import uk.jj.vigil.camera.record.Recorder
import uk.jj.vigil.core.ArmingPolicy
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.DeterrentAction
import uk.jj.vigil.core.EventRecord
import uk.jj.vigil.core.EventStore
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.NormRect
import uk.jj.vigil.core.Settings
import uk.jj.vigil.core.Zone
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** What the camera is doing right now, for the camera phone's own screen and its notification. */
data class EngineState(
    val running: Boolean = false,
    val armed: Boolean = true,
    val recordingEvent: Boolean = false,
    val currentTypes: Set<EventType> = emptySet(),
    val pictureSize: Size? = null,
    val lowLight: Boolean = false,
    val microphone: Boolean = false,
    val objectsAvailable: Boolean = true,
    val soundsAvailable: Boolean = true,
    val lastEvent: EventRecord? = null,
    val error: String? = null,
    /** True when a timetable or arm-when-away is deciding, not just the manual switch. */
    val automaticArming: Boolean = false,
    /** 0 normal; above 0 the phone is hot and the camera has lowered its own workload. */
    val thermalLevel: Int = 0,
    /** True while "pause when home" has stopped all recording because someone is in. */
    val paused: Boolean = false,
    /** True while slow-shutter night mode is in force. */
    val nightMode: Boolean = false,
)

/** What the engine reports outwards, for alerts and deterrents. Calls arrive on engine threads. */
interface EngineListener {
    /** An event clip has started, or more has been recognised in one already running. */
    fun onEvent(id: String, types: Set<EventType>, picture: Bitmap?)

    /** Something worth telling the user that has no clip of its own: tamper, behaviour, phone health. */
    fun onNotice(type: EventType, picture: Bitmap?)

    /** A detection matched the automatic deterrent rule. */
    fun onDeterrent(action: DeterrentAction, warningText: String)
}

/** Process-wide handle so the screen can reach the engine that the foreground service owns. */
object EngineHub {
    private val mutable = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = mutable.asStateFlow()

    // Set while the camera service is running and cleared when it stops, so nothing outlives it.
    @SuppressLint("StaticFieldLeak")
    @Volatile
    var engine: CameraEngine? = null
        internal set

    internal fun update(change: (EngineState) -> EngineState) = mutable.update(change)
    internal fun reset() { mutable.value = EngineState() }
}

/**
 * The camera itself: opens the lens, watches for movement, objects and sounds, and records.
 * Owned by [CameraService]; must be started and stopped on the main thread.
 */
class CameraEngine(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val settings: Settings,
    private val store: EventStore,
) : FramePipeline.Listener {

    private val main = Handler(Looper.getMainLooper())
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "vigil-analysis") }

    @Volatile private var config = CameraConfig(id = "unset")
    private var configJob: Job? = null
    private var started = false

    private var pipeline: FramePipeline? = null
    private var recorder: Recorder? = null
    private var encoder: VideoEncoder? = null
    private var audio: AudioCapture? = null
    private var audioEncoding = false
    private var soundListener: SoundListener? = null
    private var objectFinder: ObjectFinder? = null
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var boundFront = false

    private var naturalSize: Size? = null
    @Volatile private var deviceRotation = 0
    private var pendingRotation = 0
    private var orientationListener: OrientationEventListener? = null

    // Analysis-thread state.
    private var motion: MotionDetector? = null
    private var grid = ByteArray(0)
    private var lastAnalysisMs = 0L
    private var lastObjectMs = 0L
    private var smoothedGain = 1f
    private var masksDirty = true
    @Volatile private var lastFrame: Bitmap? = null
    @Volatile private var latestStill: Bitmap? = null
    @Volatile private var stillsWantedUntilMs = 0L
    @Volatile private var latestStillAtMs = 0L
    private var lastStillMs = 0L
    @Volatile private var torchOn = false
    private var manualTorch = false

    // Arming, behaviour, tamper and health.
    @Volatile var listener: EngineListener? = null
    private val arming = ArmingPolicy()
    @Volatile private var ownerHome: Boolean? = null
    @Volatile private var armedNow = true
    private var lastSecondTick = 0L
    private val tripwire = TripwireTracker()
    private val linger = LingerTracker()
    private val absence = AbsenceTracker(SystemClock.elapsedRealtime())
    private val stillness = StillnessTracker()
    private val covered = CoveredDetector()
    private val moved = MovedDetector()
    private val health = HealthMonitor()
    @Volatile private var thermalLevel = 0
    private val maskPaint = Paint().apply { color = Color.BLACK }
    private val night = NightSwitch()
    @Volatile private var nightOn = false
    @Volatile private var videoTap: EncoderSink? = null
    @Volatile private var lastVideoFormat: MediaFormat? = null

    /**
     * Somewhere else that wants the encoded video as it is made (the local network stream). It is told
     * the current video format straight away, and nothing reaches it while "pause when home" is in force.
     */
    fun setVideoTap(tap: EncoderSink?) {
        videoTap = tap
        val format = lastVideoFormat
        if (tap != null && format != null) tap.onVideoFormat(format)
    }
    @Volatile private var pausedNow = false
    private var encoderFps = 0
    private var lastDeterrentMs = 0L
    @Volatile private var stillBeforeDark: Bitmap? = null
    private var lastBrightStillMs = 0L
    private var sensorListener: SensorEventListener? = null
    private var flashing = false

    private val stampFormat = SimpleDateFormat("EEE d MMM yyyy  HH:mm:ss", Locale.UK)
    private var stampSecond = -1L
    private var stampText: String? = null

    // ------------------------------------------------------------------------------ lifecycle

    fun start() {
        if (started) return
        started = true
        EngineHub.engine = this
        EngineHub.update { EngineState(running = true) }

        configJob = owner.lifecycleScope.launch {
            val initial = settings.currentCamera()
            ownerHome = settings.ownerHome()
            config = initial
            begin(initial)
            settings.camera.collect { next ->
                if (next.id != "unset" && next != config) applyConfig(next)
            }
        }
    }

    private fun begin(initial: CameraConfig) {
        try {
            val rollingDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "rolling")
            recorder = Recorder(
                cameraId = initial.id,
                store = store,
                rollingDir = rollingDir,
                rollingCapBytes = { config.rollingStorageGb.coerceIn(1, 256) * 1024L * 1024 * 1024 },
                onEventStarted = { id, types -> onEventStarted(id, types) },
                onEventTypes = { id, types ->
                    EngineHub.update { it.copy(currentTypes = types) }
                    listener?.onEvent(id, types, lastFrame)
                    considerDeterrent(types)
                },
                onEventFinished = { record, continuing -> onEventFinished(record, continuing) },
                onError = { reportError(it) },
            ).also { it.setMaxClipMb(initial.maxClipMb) }
            pipeline = FramePipeline(this).also { p ->
                p.setMasks(initial.masks)
                p.setStamp { stamp() }
            }
            objectFinder = ObjectFinder(context)
            EngineHub.update { it.copy(objectsAvailable = objectFinder?.available == true) }
            refreshArmed(initial)
            if (initial.rollingStorageGb <= 0) recorder?.clearRolling() else applyRolling()

            startOrientationWatch()
            startMovementWatch()
            main.postDelayed(healthCheck, 5_000)
            startAudio(initial)
            bindCamera(initial)
        } catch (t: Throwable) {
            reportError(t)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        configJob?.cancel()
        orientationListener?.disable()
        orientationListener = null
        sensorListener?.let { (context.getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(it) }
        sensorListener = null
        main.removeCallbacksAndMessages(null)
        listener = null

        runCatching { provider?.unbindAll() }
        camera = null
        stopAudio()
        pipeline?.removeOutput(OUT_RECORD)
        pipeline?.removeOutput(OUT_PREVIEW)
        pipeline?.removeOutput(OUT_LIVE)
        encoder?.release()
        encoder = null
        recorder?.release()
        recorder = null
        pipeline?.release()
        pipeline = null
        analysisExecutor.shutdown()
        runCatching { analysisExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS) }
        objectFinder?.close()
        objectFinder = null
        lastFrame = null
        latestStill = null

        if (EngineHub.engine === this) EngineHub.engine = null
        EngineHub.reset()
    }

    // --------------------------------------------------------------------------- screen preview

    /** Show the live picture on the camera phone's own screen. */
    fun attachPreview(surface: Surface, width: Int, height: Int) {
        pipeline?.addOutput(OUT_PREVIEW, surface, width, height, stamped = false, maxFps = 30)
    }

    /** Must be called before the preview surface is destroyed. */
    fun detachPreview() {
        pipeline?.removeOutput(OUT_PREVIEW)
    }

    // ------------------------------------------------------------------------------- live view

    /** Send the picture to a viewer as well. Same picture as the recording, masks and date stamp included. */
    fun attachLive(surface: Surface, width: Int, height: Int) {
        pipeline?.addOutput(OUT_LIVE, surface, width, height, stamped = true, maxFps = LIVE_FPS)
    }

    /** Must be called before the live surface is released. */
    fun detachLive() {
        pipeline?.removeOutput(OUT_LIVE)
    }

    /**
     * A still picture no older than [maxAgeMs], or null if one is not ready yet. Asking keeps stills
     * being taken for the next few seconds, so a second call shortly after will succeed; when nobody
     * asks, none are taken.
     */
    fun freshStill(maxAgeMs: Long): Bitmap? {
        val now = SystemClock.elapsedRealtime()
        stillsWantedUntilMs = now + STILL_KEEP_ALIVE_MS
        return latestStill?.takeIf { now - latestStillAtMs <= maxAgeMs }
    }

    /**
     * One good-quality still of the finished picture, for the time-lapse. [onResult] gets null if the
     * camera is not running. It is called on a camera thread; do slow work elsewhere.
     */
    fun captureFrame(maxSide: Int, onResult: (Bitmap?) -> Unit) {
        val p = pipeline
        if (!started || p == null) onResult(null) else p.capture(maxSide, onResult)
    }

    /** Torch switched by hand from the viewer. Stays as set until changed. */
    fun setTorchManual(on: Boolean) {
        main.post {
            manualTorch = on
            setTorch(on)
        }
    }

    /**
     * The arm switch was flicked, on this phone or from a viewer. With a timetable or arm-when-away
     * running, this wins until those next change their mind.
     */
    fun armManually(armed: Boolean) {
        val cfg = config
        val (day, minute) = dayAndMinute()
        synchronized(arming) { arming.manual(armed, arming.automatic(cfg, day, minute, ownerHome)) }
        refreshArmed(cfg)
    }

    // ---------------------------------------------------------------------------------- config

    private fun applyConfig(next: CameraConfig) {
        val previous = config
        config = next
        masksDirty = true
        pipeline?.setMasks(next.masks)
        if (previous.armed != next.armed) {
            // The manual switch was flicked: it wins until the timetable or arm-when-away next changes its mind.
            val (day, minute) = dayAndMinute()
            synchronized(arming) { arming.manual(next.armed, arming.automatic(next, day, minute, ownerHome)) }
        }
        refreshArmed(next)
        if (previous.rollingStorageGb != next.rollingStorageGb) {
            // Switched off: stop and hand the space back. Switched on, or resized: carry on under the new limit.
            if (next.rollingStorageGb <= 0) recorder?.clearRolling() else applyRolling()
        }
        if (previous.maxClipMb != next.maxClipMb) recorder?.setMaxClipMb(next.maxClipMb)
        if (previous.useFrontLens != next.useFrontLens) bindCamera(next)
        if (previous.audioInClips != next.audioInClips || previous.sounds.isEmpty() != next.sounds.isEmpty()) {
            stopAudio()
            startAudio(next)
        }
        if (!next.torchOnDetection && torchOn && !manualTorch) setTorch(false)
    }

    // ---------------------------------------------------------------------------------- camera

    private fun bindCamera(cfg: CameraConfig) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!started) return@addListener
            try {
                val p = future.get()
                provider = p
                p.unbindAll()

                val front = cfg.useFrontLens && p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                val selector = if (front || !p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
                boundFront = selector == CameraSelector.DEFAULT_FRONT_CAMERA

                val preview = Preview.Builder()
                    .setResolutionSelector(selectorFor(Size(1920, 1080)))
                    .setTargetRotation(Surface.ROTATION_0)
                    .build()
                    .also { it.setSurfaceProvider(pipeline?.surfaceProvider) }

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(selectorFor(Size(640, 360)))
                    .setTargetRotation(Surface.ROTATION_0)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                    .also { it.setAnalyzer(analysisExecutor) { image -> analyse(image) } }

                camera = p.bindToLifecycle(owner, selector, preview, analysis)
                // A newly opened lens starts in ordinary exposure; night mode re-applies itself if still dark.
                night.reset()
                nightOn = false
                if (EngineHub.state.value.nightMode) EngineHub.update { it.copy(nightMode = false) }
                torchOn = false
                manualTorch = false
                applyRotation()
            } catch (t: Throwable) {
                reportError(t)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun selectorFor(size: Size): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
        .build()

    override fun onSourceReady(width: Int, height: Int) {
        main.post {
            if (!started) return@post
            naturalSize = Size(width, height)
            rebuildEncoder()
        }
    }

    override fun onPipelineError(error: Throwable) = reportError(error)

    /**
     * (Re)creates the video encoder to match the camera picture, the way the phone is standing, and
     * how hot the phone is: a hot phone records fewer frames, and a very hot one a smaller picture.
     */
    private fun rebuildEncoder() {
        val natural = naturalSize ?: return
        val p = pipeline ?: return
        val rotation = effectiveRotation()
        val sideways = rotation % 180 != 0
        var wanted = if (sideways) Size(natural.height, natural.width) else natural
        val level = thermalLevel
        if (level >= 2) {
            val longSide = maxOf(wanted.width, wanted.height)
            if (longSide > HOT_LONG_SIDE) {
                val scale = HOT_LONG_SIDE.toFloat() / longSide
                wanted = Size((wanted.width * scale).toInt(), (wanted.height * scale).toInt())
            }
        }
        val fps = if (level >= 1) HOT_FPS else FPS
        val size = VideoEncoder.chooseSize(wanted.width, wanted.height)

        val current = encoder
        if (current != null && current.width == size.width && current.height == size.height && encoderFps == fps) {
            p.setRotation(rotation)
            return
        }
        try {
            p.removeOutput(OUT_RECORD)
            current?.release()
            encoder = null
            p.setRotation(rotation)
            val recording = recorder ?: return
            val sink = object : EncoderSink {
                override fun onVideoFormat(format: MediaFormat) {
                    recording.onVideoFormat(format)
                    lastVideoFormat = format
                    videoTap?.onVideoFormat(format)
                }
                override fun onAudioFormat(format: MediaFormat) = recording.onAudioFormat(format)
                override fun onSample(sample: EncodedSample) {
                    recording.onSample(sample)
                    if (sample.track == EncodedSample.Track.VIDEO && !pausedNow) videoTap?.onSample(sample)
                }
                override fun onEncoderError(error: Throwable) = recording.onEncoderError(error)
            }
            val next = VideoEncoder(size.width, size.height, fps, VideoEncoder.bitRateFor(size.width, size.height, fps), sink)
            encoder = next
            encoderFps = fps
            p.addOutput(OUT_RECORD, next.inputSurface, size.width, size.height, stamped = true, maxFps = fps)
            motion = null // The analysis grid follows the picture's orientation.
            EngineHub.update { it.copy(pictureSize = size, error = null) }
        } catch (t: Throwable) {
            reportError(t)
        }
    }

    // ------------------------------------------------------------------------------ orientation

    private fun startOrientationWatch() {
        orientationListener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = ((orientation + 45) / 90 * 90) % 360
                if (snapped == pendingRotation) return
                pendingRotation = snapped
                // Only act once the phone has rested in the new position.
                main.removeCallbacks(rotationCheck)
                main.postDelayed(rotationCheck, 1500)
            }
        }.also { if (it.canDetectOrientation()) it.enable() }
    }

    private val rotationCheck = Runnable {
        if (started && pendingRotation != deviceRotation) {
            deviceRotation = pendingRotation
            applyRotation()
        }
    }

    private fun applyRotation() {
        if (naturalSize != null) rebuildEncoder() else pipeline?.setRotation(effectiveRotation())
    }

    /** Clockwise turn needed to stand the picture upright. The front lens sees the turn mirrored. */
    private fun effectiveRotation(): Int = if (boundFront) (360 - deviceRotation) % 360 else deviceRotation

    // ----------------------------------------------------------------------------------- audio

    private fun startAudio(cfg: CameraConfig) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val needed = cfg.audioInClips || cfg.sounds.isNotEmpty()
        if (!granted || !needed) {
            EngineHub.update { it.copy(microphone = false) }
            return
        }
        val sink = recorder ?: return
        val listener = SoundListener(context, enabled = { config.sounds }, onSounds = { onSounds(it) })
        soundListener = listener
        audioEncoding = cfg.audioInClips
        audio = AudioCapture(encode = cfg.audioInClips, sink = sink, onPcm = listener::onPcm).also { it.start() }
        EngineHub.update { it.copy(microphone = true, soundsAvailable = listener.available) }
    }

    private fun stopAudio() {
        audio?.stop()
        audio = null
        soundListener?.close()
        soundListener = null
        if (audioEncoding) recorder?.clearAudioFormat()
        audioEncoding = false
    }

    private fun onSounds(sounds: Set<EventType>) {
        // A smoke or CO alarm is reported even when the camera is disarmed.
        val allowed = if (armedNow) sounds else sounds.filterTo(HashSet()) { it == EventType.SMOKE_ALARM }
        if (allowed.isNotEmpty()) {
            absence.onActivity(SystemClock.elapsedRealtime())
            recorder?.trigger(allowed, lastFrame)
        }
    }

    // -------------------------------------------------------------------------------- analysis

    private fun analyse(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            val interval = if (thermalLevel > 0) ANALYSIS_INTERVAL_HOT_MS else ANALYSIS_INTERVAL_MS
            if (now - lastAnalysisMs < interval) return
            lastAnalysisMs = now
            val cfg = config

            val rotation = (image.imageInfo.rotationDegrees + effectiveRotation()) % 360
            val sideways = rotation % 180 != 0
            val gw = if (sideways) GRID_SHORT else GRID_LONG
            val gh = if (sideways) GRID_LONG else GRID_SHORT

            var detector = motion
            if (detector == null || detector.width != gw || detector.height != gh) {
                detector = MotionDetector(gw, gh)
                motion = detector
                grid = ByteArray(gw * gh)
                masksDirty = true
            }
            if (masksDirty) {
                // Masks and "ignore" zones are never examined; "watch" zones, if any, are the only place that is.
                detector.setAreas(
                    ignored = cfg.masks + cfg.zones.filter { it.mode == Zone.Mode.IGNORE }.map { it.rect },
                    watched = cfg.zones.filter { it.mode == Zone.Mode.WATCH }.map { it.rect },
                )
                masksDirty = false
            }
            detector.sensitivity = cfg.sensitivity

            fillLumaGrid(image, rotation, gw, gh, grid)
            val result = detector.process(grid)
            updateBoost(cfg, result.meanLuma)

            if (now < stillsWantedUntilMs && now - lastStillMs >= STILL_INTERVAL_MS) {
                lastStillMs = now
                latestStill = uprightBitmap(image, rotation)
                latestStillAtMs = now
            }

            // Lens covered: keep a picture from while it was still light, to send with the alert.
            if (cfg.tamperCovered) {
                if (result.meanLuma >= 40f && now - lastBrightStillMs >= 10_000) {
                    lastBrightStillMs = now
                    stillBeforeDark = uprightBitmap(image, rotation)
                }
                if (covered.onFrame(result.meanLuma, result.spread, now)) {
                    listener?.onNotice(EventType.TAMPER_COVERED, stillBeforeDark)
                }
            }

            // Once a second: arming by timetable or location, and the slow behaviour rules.
            if (now - lastSecondTick >= 1_000) {
                lastSecondTick = now
                refreshArmed(cfg)
                if (armedNow) {
                    if (absence.check(now, cfg.absentHours)) listener?.onNotice(EventType.ABSENT, uprightBitmap(image, rotation))
                    if (stillness.check(now, cfg.stoppedMinutes)) listener?.onNotice(EventType.MOTION_STOPPED, uprightBitmap(image, rotation))
                }
            }
            if (result.moving) stillness.onMotion(now)

            val recording = recorder?.isRecordingEvent == true
            if (!armedNow || (!result.moving && !recording)) return

            val found = HashSet<EventType>()
            var frame: Bitmap? = null
            val finder = objectFinder
            val objectDue = now - lastObjectMs >= if (recording) OBJECT_INTERVAL_ACTIVE_MS else OBJECT_INTERVAL_MS
            // A parked car or a sleeping dog is not an event: objects only count where something is moving.
            val region = result.region?.let { expand(it, 0.08f) }
            if (cfg.wantsObjects() && finder != null && finder.available && objectDue && region != null) {
                lastObjectMs = now
                val upright = uprightBitmap(image, rotation)
                frame = upright
                for (obj in finder.find(upright)) {
                    if (cfg.objectEnabled(obj.type) && obj.box.intersects(region)) found += obj.type
                }
            }
            if (result.moving && cfg.anyMovement) found += EventType.MOTION

            // Behaviour: tripwires follow the centre of whatever is moving; lingering follows a person.
            val moving = result.region
            if (moving != null && cfg.tripwires.isNotEmpty()) {
                val crossed = tripwire.update((moving.left + moving.right) / 2f, (moving.top + moving.bottom) / 2f, now, cfg.tripwires)
                if (crossed.isNotEmpty()) found += EventType.LINE_CROSSED
            }
            if (EventType.PERSON in found && linger.onPerson(now, cfg.lingerSeconds)) found += EventType.LINGER
            if (found.isEmpty()) return
            absence.onActivity(now)

            if (frame == null && !recording) frame = uprightBitmap(image, rotation)
            if (frame != null) lastFrame = frame
            recorder?.trigger(found, frame)
        } catch (t: Throwable) {
            Log.w(TAG, "Analysis failed", t)
        } finally {
            image.close()
        }
    }

    /** Samples the brightness plane into a small upright grid. */
    private fun fillLumaGrid(image: ImageProxy, rotation: Int, gw: Int, gh: Int, out: ByteArray) {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val sw = image.width
        val sh = image.height
        val limit = buffer.limit()
        val step = maxOf(1, minOf(sw, sh) / (GRID_SHORT * 3))

        for (gy in 0 until gh) {
            val v = (gy + 0.5f) / gh
            for (gx in 0 until gw) {
                val u = (gx + 0.5f) / gw
                val s: Float
                val t: Float
                when (rotation) {
                    90 -> { s = v; t = 1f - u }
                    180 -> { s = 1f - u; t = 1f - v }
                    270 -> { s = 1f - v; t = u }
                    else -> { s = u; t = v }
                }
                val sx = (s * sw).toInt().coerceIn(step, sw - 1 - step)
                val sy = (t * sh).toInt().coerceIn(step, sh - 1 - step)
                var sum = 0
                var n = 0
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val index = (sy + dy * step) * rowStride + (sx + dx * step) * pixelStride
                        if (index in 0 until limit) {
                            sum += buffer.get(index).toInt() and 0xFF
                            n++
                        }
                    }
                }
                out[gy * gw + gx] = (if (n == 0) 0 else sum / n).toByte()
            }
        }
    }

    private fun uprightBitmap(image: ImageProxy, rotation: Int): Bitmap {
        val raw = image.toBitmap()
        if (rotation == 0) return masked(raw)
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        val turned = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (turned !== raw) raw.recycle()
        return masked(turned)
    }

    /**
     * Blacks out the privacy masks on a still picture. Stills (alert pictures, thumbnails, the
     * pictures viewers see when no live link is up) come from the detection stream, not through the
     * recording pipeline, so the masks have to be painted on here as well.
     */
    private fun masked(picture: Bitmap): Bitmap {
        val masks = config.masks
        if (masks.isEmpty()) return picture
        val target = if (picture.isMutable) picture else picture.copy(Bitmap.Config.ARGB_8888, true).also { picture.recycle() }
        val canvas = Canvas(target)
        val w = target.width.toFloat()
        val h = target.height.toFloat()
        for (mask in masks) {
            // A touch larger than drawn, in case this stream's edges differ slightly from the recording's.
            val r = expand(mask, 0.015f)
            canvas.drawRect(r.left * w, r.top * h, r.right * w, r.bottom * h, maskPaint)
        }
        return target
    }

    private fun expand(r: NormRect, by: Float) = NormRect(r.left - by, r.top - by, r.right + by, r.bottom + by).normalised()

    /** Brightens the picture smoothly as the scene gets darker. */
    private fun updateBoost(cfg: CameraConfig, meanLuma: Float) {
        val target = if (cfg.lowLightBoost && meanLuma < 60f) (72f / maxOf(meanLuma, 18f)).coerceIn(1f, 3.6f) else 1f
        smoothedGain += (target - smoothedGain) * 0.15f
        val gain = if (smoothedGain < 1.03f) 1f else smoothedGain
        val gamma = 1f - (gain - 1f) * 0.11f
        pipeline?.setBoost(gain, gamma)
        val low = meanLuma < 45f
        if (EngineHub.state.value.lowLight != low) EngineHub.update { it.copy(lowLight = low) }

        val wantNight = if (cfg.nightMode) night.update(meanLuma, SystemClock.elapsedRealtime()) else false.also { night.reset() }
        if (wantNight != nightOn) {
            nightOn = wantNight
            main.post { applyNight(wantNight) }
        }
    }

    /**
     * Slow-shutter night mode: lets the camera hold each frame open for longer, which gathers more
     * light at the cost of smoothness. Phones differ in how far they will go; some offer nothing.
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyNight(on: Boolean) {
        val cam = camera ?: return
        try {
            val control = Camera2CameraControl.from(cam.cameraControl)
            var active = false
            if (on) {
                val ranges = Camera2CameraInfo.from(cam.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                val pick = NightSwitch.pickRange(ranges?.map { it.lower to it.upper }.orEmpty())
                if (pick != null) {
                    control.setCaptureRequestOptions(
                        CaptureRequestOptions.Builder()
                            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(pick.first, pick.second))
                            .build(),
                    )
                    active = true
                }
            } else {
                control.clearCaptureRequestOptions()
            }
            if (EngineHub.state.value.nightMode != active) EngineHub.update { it.copy(nightMode = active) }
        } catch (t: Throwable) {
            Log.w(TAG, "Night mode could not be changed", t)
        }
    }

    // ---------------------------------------------------------------------------------- events

    private fun onEventStarted(id: String, types: Set<EventType>) {
        EngineHub.update { it.copy(recordingEvent = true, currentTypes = types) }
        if (config.torchOnDetection && EngineHub.state.value.lowLight) main.post { setTorch(true) }
        listener?.onEvent(id, types, lastFrame)
        considerDeterrent(types)
    }

    /** Fires the automatic deterrent when the user's rule matches, at most once every two minutes. */
    private fun considerDeterrent(types: Set<EventType>) {
        val cfg = config
        if (!cfg.autoDeterrent || !armedNow) return
        if (types.none { it in cfg.autoDeterrentTypes }) return
        if (cfg.autoDeterrentNightOnly && !EngineHub.state.value.lowLight) return
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (lastDeterrentMs != 0L && now - lastDeterrentMs < DETERRENT_COOLDOWN_MS) return
            lastDeterrentMs = now
        }
        listener?.onDeterrent(cfg.autoDeterrentAction, cfg.warningText)
    }

    private fun onEventFinished(record: EventRecord?, continuing: Boolean) {
        if (continuing) {
            // Same event, new file: the finished part can go to Drive while recording carries on.
            if (record != null) EngineHub.update { it.copy(lastEvent = record) }
            return
        }
        EngineHub.update { it.copy(recordingEvent = false, currentTypes = emptySet(), lastEvent = record ?: it.lastEvent) }
        main.post { if (torchOn && !manualTorch && !flashing) setTorch(false) }
    }

    private fun setTorch(on: Boolean) {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) return
        torchOn = on
        runCatching { cam.cameraControl.enableTorch(on) }
        // The scene brightness is about to change sharply; do not treat that as movement.
        runCatching { analysisExecutor.execute { motion?.reset() } }
    }

    // ---------------------------------------------------------------------------------- arming

    /** Told by a viewer phone whether the owner is at home, for arm-when-away. */
    fun setOwnerHome(home: Boolean?) {
        ownerHome = home
        refreshArmed(config)
    }

    private fun dayAndMinute(): Pair<Int, Int> {
        val calendar = Calendar.getInstance()
        // Calendar counts Sunday as 1; Vigil counts Monday as 1.
        val day = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1
        return day to calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
    }

    /** Works out whether the camera is armed right now and acts if that has changed. */
    private fun refreshArmed(cfg: CameraConfig) {
        val (day, minute) = dayAndMinute()
        val home = ownerHome
        val (wouldArm, automatic) = synchronized(arming) {
            arming.isArmed(cfg, day, minute, home) to (arming.automatic(cfg, day, minute, home) != null)
        }
        // Pause when home: with someone in, nothing is detected and nothing is recorded at all.
        val paused = cfg.pauseWhenHome && home == true
        val armed = wouldArm && !paused
        val changed = armed != armedNow
        armedNow = armed
        if (paused != pausedNow) {
            pausedNow = paused
            applyRolling()
        }
        val state = EngineHub.state.value
        if (state.armed != armed || state.automaticArming != automatic || state.paused != paused) {
            EngineHub.update { it.copy(armed = armed, automaticArming = automatic, paused = paused) }
        }
        if (changed && !armed) recorder?.stopEvent()
    }

    // ------------------------------------------------------------------------ tamper and health

    private fun startMovementWatch() {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val watcher = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                val fired = moved.onSample(event.values[0], event.values[1], event.values[2], SystemClock.elapsedRealtime())
                if (fired && config.tamperMoved) {
                    listener?.onNotice(EventType.TAMPER_MOVED, latestStill ?: lastFrame)
                    // The whole picture is about to change; that is not something moving in it.
                    runCatching { analysisExecutor.execute { motion?.reset(); tripwire.reset() } }
                }
            }
        }
        sensorListener = watcher
        sensors.registerListener(watcher, accelerometer, SensorManager.SENSOR_DELAY_NORMAL)
    }

    private val healthCheck = object : Runnable {
        override fun run() {
            if (!started) return
            try {
                val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (battery != null) {
                    val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val reading = HealthReading(
                        charging = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
                        batteryPercent = if (level >= 0) level * 100 / scale else -1,
                        temperatureC = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f,
                        freeBytes = runCatching {
                            StatFs((context.getExternalFilesDir(null) ?: context.filesDir).absolutePath).availableBytes
                        }.getOrDefault(Long.MAX_VALUE),
                    )
                    val verdict = health.update(reading, SystemClock.elapsedRealtime())
                    if (config.healthAlerts) verdict.alerts.forEach { listener?.onNotice(it, null) }
                    if (verdict.thermalLevel != thermalLevel) applyThermalLevel(verdict.thermalLevel)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Health check failed", t)
            }
            main.postDelayed(this, HEALTH_INTERVAL_MS)
        }
    }

    /**
     * The rolling recording runs unless it is switched off in settings, the cameras are paused because
     * someone is home, or the phone is too hot.
     */
    private fun applyRolling() {
        recorder?.setRollingEnabled(config.rollingStorageGb > 0 && !pausedNow && thermalLevel < 2)
    }

    /** Self-protection: a hot phone does less work until it cools. */
    private fun applyThermalLevel(level: Int) {
        thermalLevel = level
        EngineHub.update { it.copy(thermalLevel = level) }
        applyRolling()
        rebuildEncoder()
    }

    /** Flashes the torch for a few seconds as a deterrent. */
    fun flashTorch(durationMs: Long = 8_000) {
        main.post {
            if (flashing || camera?.cameraInfo?.hasFlashUnit() != true) return@post
            flashing = true
            val end = SystemClock.elapsedRealtime() + durationMs
            val step = object : Runnable {
                var on = false
                override fun run() {
                    if (!started || SystemClock.elapsedRealtime() >= end) {
                        flashing = false
                        setTorch(manualTorch)
                        return
                    }
                    on = !on
                    runCatching { camera?.cameraControl?.enableTorch(on) }
                    main.postDelayed(this, 220)
                }
            }
            step.run()
        }
    }

    private fun stamp(): String? {
        val cfg = config
        if (!cfg.timestampOverlay) return null
        val second = System.currentTimeMillis() / 1000
        if (second != stampSecond) {
            stampSecond = second
            stampText = stampFormat.format(Date(second * 1000)) + "  " + cfg.name
        }
        return stampText
    }

    private fun reportError(error: Throwable) {
        Log.e(TAG, "Camera engine error", error)
        EngineHub.update { it.copy(error = error.message ?: error.javaClass.simpleName) }
    }

    private companion object {
        const val TAG = "VigilEngine"
        const val OUT_RECORD = "record"
        const val OUT_PREVIEW = "preview"
        const val OUT_LIVE = "live"
        const val LIVE_FPS = 15
        const val STILL_INTERVAL_MS = 1_000L
        const val STILL_KEEP_ALIVE_MS = 15_000L
        const val FPS = 20
        const val ANALYSIS_INTERVAL_MS = 110L
        const val ANALYSIS_INTERVAL_HOT_MS = 250L
        const val HOT_FPS = 10
        const val HOT_LONG_SIDE = 1280
        const val HEALTH_INTERVAL_MS = 30_000L
        const val DETERRENT_COOLDOWN_MS = 120_000L
        const val OBJECT_INTERVAL_MS = 350L
        const val OBJECT_INTERVAL_ACTIVE_MS = 700L
        const val GRID_LONG = 96
        const val GRID_SHORT = 54
    }
}
