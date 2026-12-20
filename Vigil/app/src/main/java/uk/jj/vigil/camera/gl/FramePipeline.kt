// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.gl

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.core.graphics.createBitmap
import uk.jj.vigil.core.NormRect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Takes the single camera stream and draws it to every place that needs it: the video encoder, the
 * on-screen preview and (later) the live stream. Because every output is drawn by the same shader,
 * privacy masks, low-light boost, zoom and the date stamp are applied identically everywhere and a
 * masked area can never leak into a recording.
 *
 * All OpenGL work happens on one private thread.
 */
class FramePipeline(private val listener: Listener) {

    interface Listener {
        /** The camera has started. [width] × [height] is the upright picture size with the phone held naturally. */
        fun onSourceReady(width: Int, height: Int)
        fun onPipelineError(error: Throwable)
    }

    private class Output(
        val egl: EGLSurface,
        val width: Int,
        val height: Int,
        val stamped: Boolean,
        val minIntervalNs: Long,
        var lastNs: Long = 0,
    )

    private val thread = HandlerThread("vigil-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private val egl = EglCore()
    private var ready = false
    private var released = false

    private var cameraTexId = 0
    private var cameraTexture: SurfaceTexture? = null
    private var bufferSize = Size(0, 0)
    private var sensorRotation = 0

    private var sceneProgram = 0
    private var sceneAPos = 0
    private var sceneATex = 0
    private var sceneUTexMatrix = 0
    private var sceneUGain = 0
    private var sceneUGamma = 0
    private var sceneUMasks = 0
    private var sceneUMaskCount = 0

    private var overlayProgram = 0
    private var overlayAPos = 0
    private var overlayURect = 0
    private var overlayTexId = 0
    private var overlayText: String? = null
    private var overlayAspect = 1f

    private val outputs = LinkedHashMap<String, Output>()
    private var pendingCapture: Pair<Int, (android.graphics.Bitmap?) -> Unit>? = null
    private val texMatrix = FloatArray(16)
    private val adjust = FloatArray(16)
    private val combined = FloatArray(16)
    private val maskUniform = FloatArray(MAX_MASKS * 4)
    private var maskCount = 0

    // Settings changed from other threads; read on the GL thread each frame.
    @Volatile private var extraRotation = 0
    @Volatile private var zoom = 1f
    @Volatile private var gain = 1f
    @Volatile private var gamma = 1f
    @Volatile private var stampProvider: (() -> String?)? = null

    private val quad: FloatBuffer = floatBuffer(
        // x, y, s, t
        -1f, -1f, 0f, 0f,
        1f, -1f, 1f, 0f,
        -1f, 1f, 0f, 1f,
        1f, 1f, 1f, 1f,
    )

    init {
        handler.post {
            try {
                egl.setup()
                buildPrograms()
                cameraTexId = createTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
                overlayTexId = createTexture(GLES20.GL_TEXTURE_2D)
                cameraTexture = SurfaceTexture(cameraTexId).apply {
                    setOnFrameAvailableListener({ drawFrame() }, handler)
                }
                ready = true
            } catch (t: Throwable) {
                Log.e(TAG, "Pipeline start failed", t)
                listener.onPipelineError(t)
            }
        }
    }

    /** Hand this to the camera's preview use case. */
    val surfaceProvider = Preview.SurfaceProvider { request: SurfaceRequest ->
        handler.post {
            val texture = cameraTexture
            if (!ready || released || texture == null) {
                request.willNotProvideSurface()
                return@post
            }
            val size = request.resolution
            bufferSize = size
            texture.setDefaultBufferSize(size.width, size.height)
            val surface = Surface(texture)
            request.setTransformationInfoListener(executor) { info ->
                sensorRotation = info.rotationDegrees
                val sideways = sensorRotation % 180 != 0
                val w = if (sideways) size.height else size.width
                val h = if (sideways) size.width else size.height
                listener.onSourceReady(w, h)
            }
            request.provideSurface(surface, executor) { surface.release() }
        }
    }

    /** Extra clockwise turn, in 90° steps, so the picture is upright however the phone is propped up. */
    fun setRotation(degrees: Int) { extraRotation = ((degrees % 360) + 360) % 360 }

    fun setZoom(value: Float) { zoom = value.coerceIn(1f, 8f) }

    /** Software brightening for dark scenes. 1.0 / 1.0 means untouched. */
    fun setBoost(gainValue: Float, gammaValue: Float) {
        gain = gainValue.coerceIn(1f, 4f)
        gamma = gammaValue.coerceIn(0.4f, 1f)
    }

    /** Areas of the upright picture that are drawn black on every output. */
    fun setMasks(masks: List<NormRect>) {
        val clean = masks.map { it.normalised() }.filterNot { it.isEmpty }.take(MAX_MASKS)
        handler.post {
            maskCount = clean.size
            clean.forEachIndexed { i, m ->
                // Shader space has its origin bottom-left; masks are stored top-left.
                maskUniform[i * 4] = m.left
                maskUniform[i * 4 + 1] = 1f - m.bottom
                maskUniform[i * 4 + 2] = m.right
                maskUniform[i * 4 + 3] = 1f - m.top
            }
        }
    }

    /** Text burned into the bottom-left corner of stamped outputs; return null for none. */
    fun setStamp(provider: (() -> String?)?) { stampProvider = provider }

    /**
     * Start drawing to [surface].
     * @param stamped true for outputs that need frame timestamps and the date stamp (recordings).
     * @param maxFps frames above this rate are skipped for this output.
     */
    fun addOutput(key: String, surface: Surface, width: Int, height: Int, stamped: Boolean, maxFps: Int) {
        handler.post {
            if (!ready || released) return@post
            removeOutputNow(key)
            try {
                val eglSurface = egl.createWindowSurface(surface)
                outputs[key] = Output(eglSurface, width, height, stamped, 1_000_000_000L / maxFps.coerceAtLeast(1) - 2_000_000L)
            } catch (t: Throwable) {
                Log.e(TAG, "Could not add output $key", t)
                listener.onPipelineError(t)
            }
        }
    }

    /**
     * Takes one still of the finished picture (masks, brightening and date stamp included), no larger
     * than [maxSide] on its longer side. [onResult] is called on the pipeline's own thread with the
     * picture, or null if none could be taken; hand any slow work to another thread.
     */
    fun capture(maxSide: Int, onResult: (android.graphics.Bitmap?) -> Unit) {
        val posted = handler.post {
            if (!ready || released) onResult(null) else {
                pendingCapture?.second?.invoke(null)
                pendingCapture = maxSide to onResult
            }
        }
        if (!posted) onResult(null)
    }

    /** Stop drawing to an output. Blocks briefly so the caller can safely release its surface afterwards. */
    fun removeOutput(key: String) {
        if (Thread.currentThread() === thread) {
            removeOutputNow(key)
            return
        }
        val done = CountDownLatch(1)
        val posted = handler.post {
            removeOutputNow(key)
            done.countDown()
        }
        if (posted) done.await(2, TimeUnit.SECONDS)
    }

    fun release() {
        val done = CountDownLatch(1)
        val posted = handler.post {
            released = true
            pendingCapture?.second?.invoke(null)
            pendingCapture = null
            try {
                outputs.keys.toList().forEach { removeOutputNow(it) }
                cameraTexture?.setOnFrameAvailableListener(null)
                cameraTexture?.release()
                cameraTexture = null
                if (ready) {
                    egl.makeBaseCurrent()
                    GLES20.glDeleteTextures(2, intArrayOf(cameraTexId, overlayTexId), 0)
                    GLES20.glDeleteProgram(sceneProgram)
                    GLES20.glDeleteProgram(overlayProgram)
                }
                egl.release()
            } catch (t: Throwable) {
                Log.w(TAG, "Pipeline release", t)
            }
            ready = false
            done.countDown()
        }
        if (posted) done.await(3, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    // ---------------------------------------------------------------------------------------- GL

    private fun removeOutputNow(key: String) {
        val out = outputs.remove(key) ?: return
        egl.makeBaseCurrent()
        egl.releaseSurface(out.egl)
    }

    private fun drawFrame() {
        val texture = cameraTexture ?: return
        if (!ready || released) return
        try {
            egl.makeBaseCurrent()
            texture.updateTexImage()
            texture.getTransformMatrix(texMatrix)
        } catch (t: Throwable) {
            Log.w(TAG, "Frame update failed", t)
            return
        }
        if (outputs.isEmpty() && pendingCapture == null) return

        val now = System.nanoTime()
        val rotation = extraRotation

        // Texture coordinates are zoomed and turned about the picture centre, then mapped through
        // the camera's own transform.
        Matrix.setIdentityM(adjust, 0)
        Matrix.translateM(adjust, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(adjust, 0, rotation.toFloat(), 0f, 0f, 1f)
        val z = 1f / zoom
        Matrix.scaleM(adjust, 0, z, z, 1f)
        Matrix.translateM(adjust, 0, -0.5f, -0.5f, 0f)
        Matrix.multiplyMM(combined, 0, texMatrix, 0, adjust, 0)

        val sideways = (sensorRotation + rotation) % 180 != 0
        val contentW = if (sideways) bufferSize.height else bufferSize.width
        val contentH = if (sideways) bufferSize.width else bufferSize.height
        if (contentW == 0 || contentH == 0) return

        val stamp = stampProvider?.invoke()
        if (stamp != overlayText) updateOverlay(stamp)

        pendingCapture?.let { (maxSide, onResult) ->
            pendingCapture = null
            val picture = try {
                captureNow(contentW, contentH, maxSide)
            } catch (t: Throwable) {
                Log.w(TAG, "Still capture failed", t)
                null
            }
            onResult(picture)
        }

        var failed: MutableList<String>? = null
        for ((key, out) in outputs) {
            if (now - out.lastNs < out.minIntervalNs) continue
            if (!egl.makeCurrent(out.egl)) {
                (failed ?: ArrayList<String>().also { failed = it }).add(key)
                continue
            }
            out.lastNs = now

            // Fit the picture inside the output without stretching.
            val scale = minOf(out.width.toFloat() / contentW, out.height.toFloat() / contentH)
            val vw = (contentW * scale).toInt().coerceAtLeast(1)
            val vh = (contentH * scale).toInt().coerceAtLeast(1)
            GLES20.glViewport(0, 0, out.width, out.height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glViewport((out.width - vw) / 2, (out.height - vh) / 2, vw, vh)

            drawScene()
            if (out.stamped && overlayText != null) drawOverlay(vw, vh)

            if (out.stamped) egl.setPresentationTime(out.egl, now)
            if (!egl.swap(out.egl)) (failed ?: ArrayList<String>().also { failed = it }).add(key)
        }
        failed?.forEach {
            Log.w(TAG, "Dropping output $it after a draw failure")
            removeOutputNow(it)
        }
    }

    /** Draws the scene into an off-screen buffer and reads it back as a picture. */
    private fun captureNow(contentW: Int, contentH: Int, maxSide: Int): android.graphics.Bitmap? {
        val scale = minOf(1f, maxSide.toFloat() / maxOf(contentW, contentH))
        val w = ((contentW * scale).toInt() / 2 * 2).coerceAtLeast(2)
        val h = ((contentH * scale).toInt() / 2 * 2).coerceAtLeast(2)
        egl.makeBaseCurrent()

        val ids = IntArray(2)
        GLES20.glGenFramebuffers(1, ids, 0)
        val target = createTexture(GLES20.GL_TEXTURE_2D)
        ids[1] = target
        try {
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, target, 0)
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) return null

            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawScene()
            if (overlayText != null) drawOverlay(w, h)

            val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return null
            pixels.rewind()
            val upsideDown = createBitmap(w, h)
            upsideDown.copyPixelsFromBuffer(pixels)
            // OpenGL's first row is the bottom of the picture.
            val flip = android.graphics.Matrix().apply { postScale(1f, -1f) }
            val upright = android.graphics.Bitmap.createBitmap(upsideDown, 0, 0, w, h, flip, false)
            if (upright !== upsideDown) upsideDown.recycle()
            return upright
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, ids, 0)
            GLES20.glDeleteTextures(1, ids, 1)
        }
    }

    private fun drawScene() {
        GLES20.glUseProgram(sceneProgram)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES20.glUniformMatrix4fv(sceneUTexMatrix, 1, false, combined, 0)
        GLES20.glUniform1f(sceneUGain, gain)
        GLES20.glUniform1f(sceneUGamma, gamma)
        GLES20.glUniform1i(sceneUMaskCount, maskCount)
        GLES20.glUniform4fv(sceneUMasks, MAX_MASKS, maskUniform, 0)
        bindQuad(sceneAPos, sceneATex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawOverlay(viewW: Int, viewH: Int) {
        // Stamp height is a fixed share of the shorter side so it reads the same in either orientation.
        val heightPx = minOf(viewW, viewH) * 0.045f
        val widthPx = heightPx * overlayAspect
        val margin = minOf(viewW, viewH) * 0.025f
        val x0 = -1f + 2f * margin / viewW
        val y0 = -1f + 2f * margin / viewH
        val x1 = x0 + 2f * widthPx / viewW
        val y1 = y0 + 2f * heightPx / viewH

        GLES20.glUseProgram(overlayProgram)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        GLES20.glUniform4f(overlayURect, x0, y0, x1, y1)
        bindQuad(overlayAPos, -1)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun updateOverlay(text: String?) {
        overlayText = text
        if (text == null) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 34f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        val padding = 10
        val textWidth = paint.measureText(text).toInt()
        val bitmap = createBitmap(textWidth + padding * 2, 48)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.argb(110, 0, 0, 0))
        canvas.drawText(text, padding.toFloat(), 36f, paint)
        overlayAspect = bitmap.width.toFloat() / bitmap.height
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        bitmap.recycle()
    }

    private fun bindQuad(posHandle: Int, texHandle: Int) {
        quad.position(0)
        GLES20.glEnableVertexAttribArray(posHandle)
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 16, quad)
        if (texHandle >= 0) {
            quad.position(2)
            GLES20.glEnableVertexAttribArray(texHandle)
            GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 16, quad)
        }
    }

    private fun buildPrograms() {
        sceneProgram = linkProgram(SCENE_VERTEX, SCENE_FRAGMENT)
        sceneAPos = GLES20.glGetAttribLocation(sceneProgram, "aPos")
        sceneATex = GLES20.glGetAttribLocation(sceneProgram, "aTex")
        sceneUTexMatrix = GLES20.glGetUniformLocation(sceneProgram, "uTexMatrix")
        sceneUGain = GLES20.glGetUniformLocation(sceneProgram, "uGain")
        sceneUGamma = GLES20.glGetUniformLocation(sceneProgram, "uGamma")
        sceneUMasks = GLES20.glGetUniformLocation(sceneProgram, "uMasks")
        sceneUMaskCount = GLES20.glGetUniformLocation(sceneProgram, "uMaskCount")

        overlayProgram = linkProgram(OVERLAY_VERTEX, OVERLAY_FRAGMENT)
        overlayAPos = GLES20.glGetAttribLocation(overlayProgram, "aPos")
        overlayURect = GLES20.glGetUniformLocation(overlayProgram, "uRect")
    }

    private fun createTexture(target: Int): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(target, ids[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun linkProgram(vertex: String, fragment: String): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertex)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "Shader link failed: ${GLES20.glGetProgramInfoLog(program)}" }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }

    private companion object {
        const val TAG = "VigilPipeline"
        const val MAX_MASKS = 8

        fun floatBuffer(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(values)
                position(0)
            }

        const val SCENE_VERTEX = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            varying vec2 vPos;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;
                vPos = aTex;
            }
        """

        const val SCENE_FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform float uGain;
            uniform float uGamma;
            uniform vec4 uMasks[8];
            uniform int uMaskCount;
            varying vec2 vTex;
            varying vec2 vPos;
            void main() {
                vec3 c = texture2D(uTex, vTex).rgb;
                c = pow(clamp(c * uGain, 0.0, 1.0), vec3(uGamma));
                for (int i = 0; i < 8; i++) {
                    if (i < uMaskCount) {
                        vec4 m = uMasks[i];
                        if (vPos.x >= m.x && vPos.x <= m.z && vPos.y >= m.y && vPos.y <= m.w) {
                            c = vec3(0.0);
                        }
                    }
                }
                gl_FragColor = vec4(c, 1.0);
            }
        """

        const val OVERLAY_VERTEX = """
            attribute vec2 aPos;
            uniform vec4 uRect;
            varying vec2 vTex;
            void main() {
                vec2 unit = aPos * 0.5 + 0.5;
                gl_Position = vec4(mix(uRect.xy, uRect.zw, unit), 0.0, 1.0);
                vTex = vec2(unit.x, 1.0 - unit.y);
            }
        """

        const val OVERLAY_FRAGMENT = """
            precision mediump float;
            uniform sampler2D uTex;
            varying vec2 vTex;
            void main() {
                gl_FragColor = texture2D(uTex, vTex);
            }
        """
    }
}
