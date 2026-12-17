package io.github.sensengutierrez.lumacam

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import androidx.core.util.Consumer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

class LutEffect(processor: LutProcessor, onError: Consumer<Throwable>) :
    CameraEffect(PREVIEW or VIDEO_CAPTURE, processor.executor, processor, onError)

/**
 * Draws every camera frame through the selected LUT on the GPU, for both the live preview and recorded video.
 * All GL state belongs to one thread.
 */
class LutProcessor : SurfaceProcessor {
    private val thread = HandlerThread("lut-gl").apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var cameraTex = 0
    private var lutTex = 0
    private var sheetCols = 1
    private var sheetRows = 1
    private var released = false

    private val outputs = LinkedHashMap<SurfaceOutput, EGLSurface>()
    private var currentInput: SurfaceTexture? = null
    private var lut: CubeLut? = null
    private var strength = 1f
    private var fx = Fx.NONE
    private var zoomOut = 1f
    private var spinning = false
    private var stretch = 1f
    private var spin = 0f
    private var spinTime = 0L
    private var uprightDegrees = 90

    private var curve = 0.6f

    // Video stabilisation by the phone's own movement.
    private var moves: Attitude? = null
    private var steadyRoom = 1f
    private var steadyHeld = 0
    private var steadyTan = 0.8f
    private val steadier = Steadier()
    private val steadyNow = FloatArray(9)
    private val still = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private var tap: FrameTap? = null

    // Live photos: the viewfinder is also drawn into a small video encoder.
    private var liveFolder: java.io.File? = null
    private var live: LiveClip? = null
    private var liveSurface: EGLSurface? = null
    private var liveLast = 0L
    private var liveTurn = 0

    // Live background blur.
    private var dof = Dof.OFF
    private var dofStrength = 0.5f
    private var focusX = 0.5f
    private var focusY = 0.5f
    private var focusSize = 0.4f
    private var blurProgram = 0
    private var maskTex = 0
    private var maskReady = false
    private var maskBusy = false
    private var maskAsked = 0L
    private var maskOld: FloatArray? = null
    private val targets = HashMap<Long, Targets>()
    private val liveMask = LiveMask()
    private var anything = false

    // Product mode: the lamps' colour taken out, and a plain colour behind the subject.
    private var whiten = false
    private val whiteNow = floatArrayOf(1f, 1f, 1f)
    private var backdrop: Int? = null

    // Time-lapse: null for normal video. Frames are added up in linear light in [sums] and shown as their mean.
    private var lapse: Lapse? = null
    private var lapseWish: Pair<java.io.File, (Boolean) -> Unit>? = null
    private var recorder: LapseRecorder? = null
    private var lapseSurface: EGLSurface? = null
    private var sums: Sums? = null
    private var summed = 0
    private var canSum = false
    private var addProgram = 0
    private var meanProgram = 0

    private class Sums(val w: Int, val h: Int, val tex: IntArray, val fbo: IntArray)
    private val texMatrix = FloatArray(16)
    private val outMatrix = FloatArray(16)

    private val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }

    init {
        handler.post {
            try {
                initGl()
            } catch (e: RuntimeException) {
                Log.e(TAG, "GL init failed", e)
            }
        }
    }

    fun setLut(value: CubeLut?) = handler.post {
        if (released || program == 0) return@post
        lut = value
        if (value != null) uploadLut(value)
    }

    fun setStrength(value: Float) = handler.post { strength = value }

    /** 1 is the plain lens; above 1 shrinks the middle and widens the edges (see Warp.squeeze). */
    fun setStretch(value: Float) = handler.post { stretch = value }

    fun setFx(value: Fx, out: Float, spins: Boolean, curved: Float) = handler.post {
        fx = value
        curve = curved
        zoomOut = out
        spinning = spins
        if (!spins) spin = 0f
    }

    /** Photos look for any subject; video, which has less time, looks for people first. */
    fun setFinder(all: Boolean) = handler.post { anything = all }

    /** The point the person chose as the subject, in the upright picture from the top left, or null. */
    fun setPick(u: Float?, v: Float?) {
        liveMask.pick = if (u == null || v == null) null else floatArrayOf(u, v)
    }

    fun setStudio(white: Boolean, colour: Int?) = handler.post {
        if (white != whiten) whiteNow.fill(1f)
        whiten = white
        backdrop = colour
    }

    /** Background blur for the preview and for video. The focus spot is in the upright picture, origin top left. */
    fun setDof(value: Dof, strength: Float, x: Float, y: Float, size: Float) = handler.post {
        if (dof != value) {
            maskReady = false
            maskOld = null
        }
        dof = value
        dofStrength = strength
        focusX = x
        focusY = y
        focusSize = size
    }

    /**
     * Steadies the picture with the movements in [source]; null switches it off. [room] is the part of the picture that
     * is kept, [held] a Surface rotation, [tan] the tangent of half the view along the picture's longer side.
     */
    fun setSteady(source: Attitude?, room: Float, held: Int, tan: Float) = handler.post {
        if ((source == null) != (moves == null) || held != steadyHeld) steadier.reset()
        moves = source
        steadyRoom = room
        steadyHeld = held
        steadyTan = tan
    }

    private fun fastCalm() = lapse?.let { Lapse.calm(it.speed) }

    private fun steady(time: Long, w: Int, h: Int, up: FloatArray) {
        still.copyInto(steadyNow)
        val source = moves ?: return
        val phone = source.at(time) ?: return
        val sideways = up[0] != 0f
        val side = minOf(w, h).toFloat()
        val nx = (if (sideways) h else w) / side
        val ny = (if (sideways) w else h) / side
        val m = steadier.frame(phone, time, steadyHeld, maxOf(nx, ny) / steadyTan, nx, ny, steadyRoom, fastCalm() ?: if (steadyRoom < 0.8f) 1.1f else 0.5f)
        // GL wants columns first.
        for (r in 0..2) for (c in 0..2) steadyNow[c * 3 + r] = m[r * 3 + c]
    }

    private var lens: LensFix? = null
    private var probe: Pair<Float, (FloatArray) -> Unit>? = null

    /** Repairs the picture of the hidden ultrawide; null for lenses that need nothing. */
    fun setLens(value: LensFix?) = handler.post { lens = value }

    /**
     * Measures the average colour of the middle [part] (0..1) of the next frame, before colour correction. [done] runs
     * on the GL thread.
     */
    fun measure(part: Float, done: (FloatArray) -> Unit) = handler.post { probe = part to done }

    private fun serveProbe(w: Int, h: Int, up: FloatArray) {
        val (part, done) = probe ?: return
        probe = null
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        val t = targets(48, 48)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, t.fbo[0])
        val was = lens
        lens = was?.let { LensFix(crop = part) }
        onlyPart = part
        draw(w, h, up, PASS_UPRIGHT, null, 48, 48)
        onlyPart = 0f
        lens = was
        val px = ByteBuffer.allocateDirect(48 * 48 * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, 48, 48, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        val mean = FloatArray(3)
        for (i in 0 until 48 * 48) for (c in 0..2) mean[c] += (px.get(i * 4 + c).toInt() and 255) / 255f / (48 * 48)
        done(mean)
    }

    /** Overrides how much of the frame is shown; 0 leaves it to the lens. */
    private var onlyPart = 0f

    /** Lets [value] look at upright frames of the preview; null ends that. */
    fun setTap(value: FrameTap?) = handler.post { tap = value }

    private fun serveTap(t: FrameTap, w: Int, h: Int, up: FloatArray) {
        val sideways = up[0] != 0f
        val uw = if (sideways) h else w
        val uh = if (sideways) w else h
        val gh = minOf(1200, uh)
        val gw = gh * uw / uh / 4 * 4
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        val to = targets(gw, gh)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, to.fbo[0])
        onlyPart = 1f // panoramas count on the full view
        draw(w, h, up, PASS_UPRIGHT, null, gw, gh)
        onlyPart = 0f
        val px = ByteBuffer.allocateDirect(gw * gh * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, gw, gh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        px.position(0)
        t.frame(px, gw, gh)
    }

    /** Starts keeping the last seconds for live photos, with clips written to [folder]; null stops it. */
    fun setLive(folder: java.io.File?) = handler.post {
        liveFolder = folder
        if (folder == null) dropLive()
    }

    /** Cuts a clip around this moment. The answer comes a little later, and is null when there is no clip. */
    fun cutLive(): java.util.concurrent.Future<LiveCut?> {
        val answer = java.util.concurrent.CompletableFuture<LiveCut?>()
        handler.post { live?.cut(liveLast / 1000, liveTurn, answer) ?: answer.complete(null) }
        return answer
    }

    private fun dropLive() {
        liveSurface?.let(::destroySurface)
        liveSurface = null
        live?.close()
        live = null
    }

    private fun drawLive(w: Int, h: Int, up: FloatArray, small: Int?, time: Long) {
        val folder = liveFolder ?: return
        if (live != null && time >= liveLast && time - liveLast < 30_000_000L) return
        if (live?.shape != w to h || time < liveLast) dropLive()
        val clip = live ?: try {
            LiveClip(folder, w, h).also {
                live = it
                liveSurface = EGL14.eglCreateWindowSurface(display, config, it.surface, intArrayOf(EGL14.EGL_NONE), 0)
            }
        } catch (e: Exception) {
            Log.e(TAG, "live clip", e)
            liveFolder = null
            return
        }
        val surface = liveSurface
        if (surface == null || !EGL14.eglMakeCurrent(display, surface, surface, context)) return
        liveLast = time
        liveTurn = turnOf(up)
        draw(w, h, up, PASS_FINAL, small, clip.w, clip.h)
        EGLExt.eglPresentationTimeANDROID(display, surface, time)
        EGL14.eglSwapBuffers(display, surface)
    }

    /** Starts a time-lapse into [file]. The viewfinder goes on as always. [done]: see [LapseRecorder]. */
    fun startLapse(speed: Int, file: java.io.File, done: (Boolean) -> Unit) = handler.post {
        endLapse()
        lapse = Lapse(speed)
        lapseWish = file to done
        summed = 0
    }

    fun stopLapse() = handler.post { endLapse() }

    private fun endLapse() {
        val was = lapse ?: return
        Log.i(TAG, "time-lapse ${was.speed}x ended, mixing ${if (canSum) "on" else "off"}")
        lapse = null
        dropSums()
        lapseSurface?.let(::destroySurface)
        lapseSurface = null
        recorder?.finish()
        recorder = null
        // Not one frame came.
        lapseWish?.second?.invoke(false)
        lapseWish = null
    }

    private fun drawLapse(w: Int, h: Int, up: FloatArray, small: Int?, now: Long) {
        val clock = lapse ?: return
        lapseWish?.let { (file, done) ->
            lapseWish = null
            try {
                val r = LapseRecorder(file, w, h, turnOf(up), done)
                recorder = r
                lapseSurface = EGL14.eglCreateWindowSurface(display, config, r.surface, intArrayOf(EGL14.EGL_NONE), 0)
            } catch (e: Exception) {
                Log.e(TAG, "time-lapse", e)
                if (recorder == null) done(false)
            }
        }
        val r = recorder ?: return
        val surface = lapseSurface ?: return
        val step = clock.step(now)
        if (step == Lapse.Step.SKIP) return
        val mix = sums(r.w, r.h)
        if (mix != null) addFrame(mix, w, h, up, small)
        if (step == Lapse.Step.ADD || !EGL14.eglMakeCurrent(display, surface, surface, context)) return
        if (mix != null) {
            copy(meanProgram, mix.tex[1], r.w, r.h, 1f / summed)
            summed = 0
        } else draw(w, h, up, PASS_FINAL, small, r.w, r.h)
        EGLExt.eglPresentationTimeANDROID(display, surface, clock.time)
        EGL14.eglSwapBuffers(display, surface)
    }

    private fun turnOf(up: FloatArray) = if (up[0] > 0.5f) 270 else if (up[0] < -0.5f) 90 else if (up[1] < 0) 180 else 0

    private fun dropSums() {
        val s = sums ?: return
        sums = null
        if (released) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        GLES30.glDeleteFramebuffers(2, s.fbo, 0)
        GLES30.glDeleteTextures(2, s.tex, 0)
    }

    /** One texture for the finished frame, and one with room for the sum of many. Null when the GPU cannot do that. */
    private fun sums(w: Int, h: Int): Sums? {
        if (!canSum) return null
        sums?.let { if (it.w == w && it.h == h) return it }
        dropSums()
        val s = Sums(w, h, IntArray(2), IntArray(2))
        GLES30.glGenTextures(2, s.tex, 0)
        GLES30.glGenFramebuffers(2, s.fbo, 0)
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) Unit
        var fine = true
        for (i in 0..1) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, s.tex[i])
            plainTexture()
            if (i == 0) GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            else GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, s.fbo[i])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, s.tex[i], 0)
            fine = fine && GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        sums = s
        if (!fine || GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            Log.w(TAG, "time-lapse: no room to mix frames")
            canSum = false
            dropSums()
            return null
        }
        return s
    }

    private fun addFrame(s: Sums, w: Int, h: Int, up: FloatArray, small: Int?) {
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, s.fbo[0])
        draw(w, h, up, PASS_FINAL, small, s.w, s.h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, s.fbo[1])
        if (summed == 0) {
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        }
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
        copy(addProgram, s.tex[0], s.w, s.h, 1f)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        summed++
    }

    private fun copy(with: Int, tex: Int, w: Int, h: Int, by: Float) {
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(with)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(with, "uSrc"), 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(with, "uBy"), by)
        quad()
    }

    /** How far the sensor picture must be turned clockwise to stand upright, from how the phone is held. */
    fun setUpright(degrees: Int) = handler.post { uprightDegrees = degrees }

    /**
     * Direction of "up" in an output, as (x, y) with y pointing up. Output buffers are not always upright: CameraX
     * leaves the turning of shared preview and video buffers to whoever shows them.
     */
    private fun up(output: SurfaceOutput): FloatArray {
        val a = Math.toRadians(uprightDegrees.toDouble())
        val v = floatArrayOf(-sin(a).toFloat(), -cos(a).toFloat())
        output.sensorToBufferTransform.mapVectors(v)
        return if (abs(v[0]) > abs(v[1])) floatArrayOf(sign(v[0]), 0f) else floatArrayOf(0f, if (v[1] > 0) -1f else 1f)
    }

    /** The planet's current turn, so that a photo matches what was on screen. */
    @Volatile var spinNow = 0f
        private set

    override fun onInputSurface(request: SurfaceRequest) {
        if (released || program == 0) {
            request.willNotProvideSurface()
            return
        }
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
        for ((k, v) in listOf(
            GLES30.GL_TEXTURE_MIN_FILTER to GLES30.GL_LINEAR,
            GLES30.GL_TEXTURE_MAG_FILTER to GLES30.GL_LINEAR,
            GLES30.GL_TEXTURE_WRAP_S to GLES30.GL_CLAMP_TO_EDGE,
            GLES30.GL_TEXTURE_WRAP_T to GLES30.GL_CLAMP_TO_EDGE,
        )) GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, v)

        val texture = SurfaceTexture(tex[0])
        texture.setDefaultBufferSize(request.resolution.width, request.resolution.height)
        val surface = Surface(texture)
        currentInput = texture
        cameraTex = tex[0]
        texture.setOnFrameAvailableListener({ onFrame(it, tex[0]) }, handler)
        request.provideSurface(surface, executor) {
            texture.setOnFrameAvailableListener(null)
            if (currentInput === texture) currentInput = null
            texture.release()
            surface.release()
            if (!released) GLES30.glDeleteTextures(1, tex, 0)
        }
    }

    override fun onOutputSurface(output: SurfaceOutput) {
        if (released || program == 0) {
            output.close()
            return
        }
        val surface = output.getSurface(executor) {
            outputs.remove(output)?.let { destroySurface(it) }
            output.close()
        }
        val egl = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (egl == null || egl == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreateWindowSurface failed: ${EGL14.eglGetError()}")
            output.close()
        } else {
            outputs[output] = egl
            Log.i(TAG, "output for ${output.targets}: ${output.size}")
        }
    }

    private fun onFrame(texture: SurfaceTexture, texId: Int) {
        if (released) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        texture.updateTexImage()
        if (texture !== currentInput) return
        cameraTex = texId
        texture.getTransformMatrix(texMatrix)
        val dt = ((texture.timestamp - spinTime) / 1e9f).coerceIn(0f, 0.2f)
        spinTime = texture.timestamp
        if (spinning) spin = (spin + dt * 0.35f) % (2 * Math.PI.toFloat())
        spinNow = spin
        val list = outputs.entries.toList()
        // In the video modes CameraX may share one output between viewfinder and recorder; then that one is the viewfinder too.
        val view = (list.firstOrNull { it.key.targets and CameraEffect.VIDEO_CAPTURE == 0 } ?: list.firstOrNull())
        val film = (list.firstOrNull { it.key.targets and CameraEffect.VIDEO_CAPTURE != 0 } ?: view)?.key
        view?.let {
            steady(texture.timestamp, it.key.size.width, it.key.size.height, up(it.key))
        }
        for ((output, surface) in list) {
            val isView = output === view?.key
            output.updateTransformMatrix(outMatrix, texMatrix)
            val up = up(output)
            val w = output.size.width
            val h = output.size.height
            if (isView && probe != null) serveProbe(w, h, up)
            if (isView) tap?.let { if (it.wants(texture.timestamp)) serveTap(it, w, h, up) }
            val blur = dof != Dof.OFF && fx == Fx.NONE
            if (blur && dof == Dof.SUBJECT && isView) askForMask(w, h, up)
            val small = if (blur) drawBlur(w, h, up) else null
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                Log.w(TAG, "eglMakeCurrent failed: ${EGL14.eglGetError()}")
                continue
            }
            draw(w, h, up, PASS_FINAL, small)
            EGLExt.eglPresentationTimeANDROID(display, surface, texture.timestamp)
            EGL14.eglSwapBuffers(display, surface)
            if (isView) drawLive(w, h, up, small, texture.timestamp)
            if (output === film) drawLapse(w, h, up, small, texture.timestamp)
        }
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
    }

    /** Two small textures to blur back and forth between. */
    private class Targets(val w: Int, val h: Int, val tex: IntArray, val fbo: IntArray)

    private fun targets(w: Int, h: Int): Targets = targets.getOrPut(w.toLong() shl 32 or h.toLong()) {
        val tex = IntArray(2)
        val fbo = IntArray(2)
        GLES30.glGenTextures(2, tex, 0)
        GLES30.glGenFramebuffers(2, fbo, 0)
        for (i in 0..1) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[i])
            plainTexture()
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null,
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[i])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex[i], 0,
            )
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        Targets(w, h, tex, fbo)
    }

    private fun plainTexture() {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    /** Renders the background alone, small and blurred. Returns its texture. */
    private fun drawBlur(w: Int, h: Int, up: FloatArray): Int {
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        val k = maxOf(1, minOf(w, h) / 270)
        val t = targets(w / k, h / k)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, t.fbo[0])
        draw(w, h, up, PASS_BACKGROUND, null, t.w, t.h)
        GLES30.glUseProgram(blurProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(blurProgram, "uSrc"), 0)
        val step = GLES30.glGetUniformLocation(blurProgram, "uStep")
        val reach = minOf(t.w, t.h) * (0.006f + 0.05f * dofStrength) / 6f
        for (round in 0..1) for (axis in 0..1) {
            val size = reach * if (round == 0) 1f else 0.45f
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, t.fbo[1 - axis])
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t.tex[axis])
            GLES30.glUniform2f(step, if (axis == 0) size / t.w else 0f, if (axis == 1) size / t.h else 0f)
            quad()
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return t.tex[0]
    }

    /** Sends a small upright copy of the frame to the person finder, at most one at a time. */
    private fun askForMask(w: Int, h: Int, up: FloatArray) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (maskBusy || now - maskAsked < 60) return
        maskBusy = true
        maskAsked = now
        val sideways = up[0] != 0f
        val uw = if (sideways) h else w
        val uh = if (sideways) w else h
        val mw = 448 * uw / maxOf(uw, uh)
        val mh = 448 * uh / maxOf(uw, uh)
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        val t = targets(mw, mh)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, t.fbo[0])
        draw(w, h, up, PASS_UPRIGHT, null, mw, mh)
        val px = ByteBuffer.allocateDirect(mw * mh * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, mw, mh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        px.position(0)
        if (whiten) {
            val ints = px.asIntBuffer()
            val g = Studio.white(mw * mh / 16) { i ->
                val p = ints.get(i / (mw / 4) * 4 % mh * mw + i % (mw / 4) * 4)
                // Bytes are R, G, B, A.
                (p and 255 shl 16) or (p and 0xFF00) or (p ushr 16 and 255)
            }
            for (c in 0..2) whiteNow[c] += (g[c] - whiteNow[c]) * 0.25f
        }
        liveMask.find(px, mw, mh, anything, executor) { plane ->
            maskBusy = false
            if (!released && dof == Dof.SUBJECT) takeMask(plane)
        }
    }

    private fun takeMask(plane: Plane?) {
        maskReady = plane != null
        if (plane == null) {
            maskOld = null
            return
        }
        // Mixing with the previous answer calms the outline.
        val old = maskOld
        if (old != null && old.size == plane.v.size) for (i in old.indices) plane.v[i] = old[i] * 0.35f + plane.v[i] * 0.65f
        maskOld = plane.v
        val bytes = ByteBuffer.allocateDirect(plane.v.size * 4)
        for (v in plane.v) {
            val b = (v.coerceIn(0f, 1f) * 255f).toInt().toByte()
            bytes.put(b).put(b).put(b).put(-1)
        }
        bytes.position(0)
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, plane.w, plane.h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bytes,
        )
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun quad() {
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
    }

    /** [width] x [height] is the output being worked for; the view size differs when drawing a small copy of it. */
    private fun draw(
        width: Int, height: Int, up: FloatArray, pass: Int, blurred: Int?, viewW: Int = width, viewH: Int = height,
    ) {
        GLES30.glViewport(0, 0, viewW, viewH)
        GLES30.glUseProgram(program)
        GLES30.glUniform1i(loc("uPass"), pass)
        GLES30.glUniformMatrix3fv(loc("uSteady"), 1, false, steadyNow, 0)
        val fix = lens
        GLES30.glUniform1f(loc("uPart"), if (onlyPart > 0f) onlyPart else fix?.crop ?: 1f)
        GLES30.glUniform1f(loc("uDiag"), if (fix == null) 0f else LensFix.diagonal(width.toFloat(), height.toFloat()) * 2 / minOf(width, height))
        GLES30.glUniform3f(loc("uGain"), fix?.red ?: 1f, fix?.green ?: 1f, fix?.blue ?: 1f)
        // Without a person the AI blur falls back to the focus spot.
        GLES30.glUniform3f(loc("uWhite"), whiteNow[0], whiteNow[1], whiteNow[2])
        val back = backdrop
        GLES30.glUniform4f(
            loc("uBack"), ((back ?: 0) ushr 16 and 255) / 255f, ((back ?: 0) ushr 8 and 255) / 255f, ((back ?: 0) and 255) / 255f,
            if (back != null && maskReady && dof == Dof.SUBJECT && fx == Fx.NONE) 1f else 0f,
        )
        val kind = if (pass == PASS_UPRIGHT || fx != Fx.NONE) 0 else if (dof == Dof.SUBJECT && maskReady) 1 else if (dof == Dof.OFF || backdrop != null) 0 else 2
        GLES30.glUniform1i(loc("uDof"), kind)
        GLES30.glUniform2f(loc("uFocus"), focusX, 1f - focusY)
        GLES30.glUniform1f(loc("uFocusSize"), 0.12f + 0.5f * focusSize)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        GLES30.glUniform1i(loc("uMask"), 2)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurred ?: lutTex)
        GLES30.glUniform1i(loc("uBlurred"), 3)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTex)
        GLES30.glUniform1i(loc("uCamera"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTex)
        GLES30.glUniform1i(loc("uLut"), 1)
        GLES30.glUniform2f(loc("uGrid"), sheetCols.toFloat(), sheetRows.toFloat())
        GLES30.glUniformMatrix4fv(loc("uMatrix"), 1, false, outMatrix, 0)
        val l = lut
        GLES30.glUniform1f(loc("uStrength"), if (l == null) 0f else strength)
        GLES30.glUniform1f(loc("uSize"), (l?.size ?: 2).toFloat())
        val min = l?.domainMin ?: floatArrayOf(0f, 0f, 0f)
        val max = l?.domainMax ?: floatArrayOf(1f, 1f, 1f)
        GLES30.glUniform3f(loc("uMin"), min[0], min[1], min[2])
        GLES30.glUniform3f(loc("uMax"), max[0], max[1], max[2])
        val side = minOf(width, height).toFloat()
        val sideways = up[0] != 0f
        val nx = (if (sideways) height else width) / side
        val ny = (if (sideways) width else height) / side
        GLES30.glUniform2f(loc("uUp"), up[0], up[1])
        GLES30.glUniform2f(loc("uBuffer"), width / side, height / side)
        val corner = hypot(nx, ny)
        GLES30.glUniform1i(loc("uFx"), fx.ordinal)
        GLES30.glUniform1f(loc("uStretch"), stretch)
        GLES30.glUniform2f(loc("uHalf"), nx, ny)
        GLES30.glUniform1f(loc("uRim"), if (fx == Fx.ACTION) corner else corner + (1f - corner) * zoomOut)
        GLES30.glUniform1f(loc("uBend"), Warp.bend(fx, curve))
        GLES30.glUniform1f(loc("uPlanet"), Warp.globe(fx, zoomOut))
        GLES30.glUniform1f(loc("uShade"), Warp.shade(fx, zoomOut))
        GLES30.glUniform1f(loc("uTall"), (1 + 0.45f * (ny / nx - 1)).coerceIn(1f, 1.35f))
        GLES30.glUniform1f(loc("uSpin"), spin)
        quad()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private val locations = HashMap<String, Int>()
    private fun loc(name: String) = locations.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }

    /**
     * The cube is stored as a sheet of blue slices in an ordinary 8-bit 2D texture and blended between slices in the
     * shader. That works on every GPU, unlike float 3D textures.
     */
    private fun uploadLut(l: CubeLut) {
        val n = l.size
        val cols = ceil(sqrt(n.toFloat())).toInt()
        val rows = (n + cols - 1) / cols
        val width = cols * n
        val sheet = ByteBuffer.allocateDirect(width * rows * n * 4)
        for (z in 0 until n) for (y in 0 until n) for (x in 0 until n) {
            val src = ((z * n + y) * n + x) * 3
            val dst = ((z / cols * n + y) * width + z % cols * n + x) * 4
            for (c in 0..2) sheet.put(dst + c, (l.data[src + c].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
            sheet.put(dst + 3, -1)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, width, rows * n, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, sheet,
        )
        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) Log.e(TAG, "LUT upload: GL error $error")
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        sheetCols = cols
        sheetRows = rows
    }

    private fun initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        config = configs[0]
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "eglMakeCurrent" }

        val tex = IntArray(2)
        GLES30.glGenTextures(2, tex, 0)
        maskTex = tex[1]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        plainTexture()
        lutTex = tex[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTex)
        for (p in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T)) {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, p, GLES30.GL_CLAMP_TO_EDGE)
        }
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        uploadLut(CubeLut(null, 2, FloatArray(24)))
        blurProgram = link(VERTEX, BLUR)
        addProgram = link(VERTEX, ADD)
        meanProgram = link(VERTEX, MEAN)
        canSum = (GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: "").let { "EXT_color_buffer_float" in it || "EXT_color_buffer_half_float" in it }
        program = link(VERTEX, FRAGMENT)
    }

    private fun link(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES30.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "program: " + GLES30.glGetProgramInfoLog(p) }
        return p
    }

    private fun destroySurface(s: EGLSurface) {
        if (released) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        EGL14.eglDestroySurface(display, s)
    }

    fun release() {
        handler.post {
            for ((output, surface) in outputs.entries.toList()) {
                destroySurface(surface)
                output.close()
            }
            outputs.clear()
            dropLive()
            endLapse()
            released = true
            liveMask.close()
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, pbuffer)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
            }
        }
        // Leave a moment for CameraX to hand back its surfaces on this thread.
        handler.postDelayed({ thread.quitSafely() }, 3000)
    }

    companion object {
        private const val TAG = "LutProcessor"
        private const val PASS_FINAL = 0
        private const val PASS_BACKGROUND = 1
        private const val PASS_UPRIGHT = 2

        private const val BLUR = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uStep;
in vec2 vUv;
out vec4 fragColor;
void main() {
  vec4 sum = vec4(0.0);
  float total = 0.0;
  for (int i = -7; i <= 7; i++) {
    float w = exp(-float(i * i) / 24.0);
    sum += texture(uSrc, vUv + uStep * float(i)) * w;
    total += w;
  }
  fragColor = sum / total;
}"""

        /** Squares stand in for linear light. */
        private const val ADD = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
in vec2 vUv;
out vec4 fragColor;
void main() {
  vec3 c = texture(uSrc, vUv).rgb;
  fragColor = vec4(c * c, 1.0);
}"""

        private const val MEAN = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform float uBy;
in vec2 vUv;
out vec4 fragColor;
void main() { fragColor = vec4(sqrt(texture(uSrc, vUv).rgb * uBy), 1.0); }"""

        private const val VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
out vec2 vUv;
void main() {
  gl_Position = vec4(aPos, 0.0, 1.0);
  vUv = aPos * 0.5 + 0.5;
}"""

        private const val FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uCamera;
uniform sampler2D uLut;
uniform vec2 uGrid;
uniform float uStrength;
uniform float uSize;
uniform mat4 uMatrix;
uniform float uStretch;
uniform int uFx;          // same formulas as Warp.kt
uniform vec2 uHalf;       // half size of the upright picture
uniform vec2 uBuffer;     // half size of the buffer
uniform vec2 uUp;
uniform float uRim;
uniform float uBend;
uniform float uShade;
uniform float uPart;       // how much of the frame is shown
uniform float uDiag;       // half the sensor's diagonal, 0 when the lens needs no repair
uniform vec3 uGain;
uniform mat3 uSteady;     // output point to frame point, in the upright picture
uniform float uPlanet;
uniform float uTall;
uniform float uSpin;
uniform int uPass;        // 0 final, 1 background for blurring, 2 upright copy for the AI
uniform int uDof;         // 0 off, 1 AI mask, 2 focus spot (same formula as Masks.focus)
uniform vec2 uFocus;
uniform float uFocusSize;
uniform sampler2D uMask;
uniform sampler2D uBlurred;
uniform vec3 uWhite;
uniform vec4 uBack;         // colour behind the subject; a is 1 when it is used
uniform vec3 uMin;
uniform vec3 uMax;
in vec2 vUv;
out vec4 fragColor;
const float PI = 3.14159265;
vec3 camera(vec2 uv) {
  vec2 b = (uv - 0.5) * 2.0 * uBuffer * uPart;
  vec2 side = vec2(uUp.y, -uUp.x);
  vec3 p = uSteady * vec3(dot(b, side), dot(b, uUp), 1.0);
  b = p.x / p.z * side + p.y / p.z * uUp;
  uv = b / (2.0 * uBuffer) + 0.5;
  vec3 c = texture(uCamera, (uMatrix * vec4(uv, 0.0, 1.0)).xy).rgb;
  // Same as LensFix.lift.
  if (uDiag > 0.0) c = min(c * uGain * (1.0 + 0.75 * smoothstep(0.6, 0.97, length(b) / uDiag)), vec3(1.0));
  return c;
}
vec3 upright(vec2 uv) {
  vec2 q = (uv - 0.5) * 2.0 * uHalf;
  return camera((q.x * vec2(uUp.y, -uUp.x) + q.y * uUp) / (2.0 * uBuffer) + 0.5);
}
vec2 squeeze(vec2 uv) {
  vec2 q = uv * 2.0 - 1.0;
  return q * (uStretch - (uStretch - 1.0) * q * q) * 0.5 + 0.5;
}
// How much of this pixel is in focus.
float sharp() {
  vec2 b = (squeeze(vUv) - 0.5) * 2.0 * uBuffer;
  vec2 uv = vec2(dot(b, vec2(uUp.y, -uUp.x)), dot(b, uUp)) / (2.0 * uHalf) + 0.5;
  if (uDof == 1) return smoothstep(0.3, 0.7, texture(uMask, vec2(uv.x, 1.0 - uv.y)).r);
  float r = length((uv - uFocus) * uHalf);
  return 1.0 - smoothstep(uFocusSize * 0.75, uFocusSize * 1.7, r);
}
vec3 scene() {
  if (uFx == 0) {
    return camera(squeeze(vUv));
  }
  vec2 b = (vUv - 0.5) * 2.0 * uBuffer;
  vec2 p = vec2(dot(b, vec2(uUp.y, -uUp.x)), dot(b, uUp));   // x right, y up
  float r = length(p);
  if (uFx == 1 || uFx == 3) {
    float a = r / uRim;
    float k = r < 1e-5 ? uBend / tan(uBend) : tan(min(a, 1.0) * uBend) / tan(uBend) / a;
    vec2 uv = p * k / (2.0 * uHalf) + 0.5;
    bool inside = all(greaterThanEqual(uv, vec2(0.0))) && all(lessThanEqual(uv, vec2(1.0)));
    return inside ? upright(uv) * (uFx == 3 ? 1.0 : (1.0 - uShade * smoothstep(0.86, 1.0, a)) * smoothstep(1.0, 0.995, a)) : vec3(0.0);
  }
  float t = (atan(p.x, uFx == 4 ? -p.y : p.y) + uSpin) / PI;
  t -= 2.0 * floor((t + 1.0) / 2.0);
  float a = abs(t);
  float side = a <= 0.5 ? a : 0.5 - (a - 0.5) * 0.3;
  vec2 uv = vec2(0.5 + (t < 0.0 ? -side : side), 2.0 / PI * atan(r / uPlanet) / uTall);
  if (uFx == 4) uv.y = 1.0 - uv.y;
  float seam = 0.5 * smoothstep(0.72, 1.0, a);
  return mix(upright(uv), upright(vec2(1.0 - uv.x, uv.y)), seam);
}
vec3 slice(vec2 rg, float z) {
  vec2 tile = vec2(mod(z, uGrid.x), floor(z / uGrid.x));
  return texture(uLut, (tile * uSize + rg + 0.5) / (uGrid * uSize)).rgb;
}
void main() {
  if (uPass == 2) {
    fragColor = vec4(upright(vec2(vUv.x, 1.0 - vUv.y)), 1.0);
    return;
  }
  vec3 c = scene();
  if (uPass == 1) {
    // Only a cut-out subject has to be kept out of the blur; small weights would show as blotches of colour.
    float w = uDof == 1 ? max(1.0 - smoothstep(0.1, 0.6, sharp()), 0.12) : 1.0;
    fragColor = vec4(c * w, w);
    return;
  }
  if (uDof != 0 && uBack.a < 0.5) {
    vec4 soft = texture(uBlurred, vUv);
    c = mix(soft.rgb / max(soft.a, 0.004), c, sharp());
  }
  // What is burnt out is white already; same as Studio.balance.
  c = min(c * mix(uWhite, vec3(1.0), smoothstep(0.86, 1.0, min(c.r, min(c.g, c.b)))), vec3(1.0));
  vec3 p = clamp((c - uMin) / (uMax - uMin), 0.0, 1.0) * (uSize - 1.0);
  float z = min(floor(p.b), uSize - 2.0);
  vec3 graded = mix(slice(p.rg, z), slice(p.rg, z + 1.0), p.b - z);
  c = mix(c, graded, uStrength);
  if (uBack.a > 0.5) {
    vec2 b = (vUv - 0.5) * 2.0 * uBuffer;
    float down = 0.5 - dot(b, uUp) / (2.0 * uHalf.y);
    float grain = (fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) / 255.0;
    c = mix(uBack.rgb * (1.0 - 0.035 * smoothstep(0.35, 1.0, down)) + grain, c, sharp());
  }
  fragColor = vec4(c, 1.0);
}"""
    }
}
