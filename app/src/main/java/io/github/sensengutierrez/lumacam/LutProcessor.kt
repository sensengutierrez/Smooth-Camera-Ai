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

    fun setFx(value: Fx, out: Float, spins: Boolean) = handler.post {
        fx = value
        zoomOut = out
        spinning = spins
        if (!spins) spin = 0f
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
        for ((output, surface) in outputs.entries.toList()) {
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                Log.w(TAG, "eglMakeCurrent failed: ${EGL14.eglGetError()}")
                continue
            }
            output.updateTransformMatrix(outMatrix, texMatrix)
            draw(output.size.width, output.size.height, up(output))
            EGLExt.eglPresentationTimeANDROID(display, surface, texture.timestamp)
            EGL14.eglSwapBuffers(display, surface)
        }
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
    }

    private fun draw(width: Int, height: Int, up: FloatArray) {
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(program)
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
        GLES30.glUniform1f(loc("uRim"), corner + (1f - corner) * zoomOut)
        GLES30.glUniform1f(loc("uPlanet"), 0.95f + (0.26f - 0.95f) * zoomOut)
        GLES30.glUniform1f(loc("uTall"), (1 + 0.45f * (ny / nx - 1)).coerceIn(1f, 1.35f))
        GLES30.glUniform1f(loc("uSpin"), spin)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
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

        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        lutTex = tex[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTex)
        for (p in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T)) {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, p, GLES30.GL_CLAMP_TO_EDGE)
        }
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        uploadLut(CubeLut(null, 2, FloatArray(24)))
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
            released = true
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
uniform float uPlanet;
uniform float uTall;
uniform float uSpin;
uniform vec3 uMin;
uniform vec3 uMax;
in vec2 vUv;
out vec4 fragColor;
const float PI = 3.14159265;
const float BEND = 1.2;
vec3 camera(vec2 uv) {
  return texture(uCamera, (uMatrix * vec4(uv, 0.0, 1.0)).xy).rgb;
}
vec3 upright(vec2 uv) {
  vec2 q = (uv - 0.5) * 2.0 * uHalf;
  return camera((q.x * vec2(uUp.y, -uUp.x) + q.y * uUp) / (2.0 * uBuffer) + 0.5);
}
vec3 scene() {
  if (uFx == 0) {
    vec2 q = vUv * 2.0 - 1.0;
    return camera(q * (uStretch - (uStretch - 1.0) * q * q) * 0.5 + 0.5);
  }
  vec2 b = (vUv - 0.5) * 2.0 * uBuffer;
  vec2 p = vec2(dot(b, vec2(uUp.y, -uUp.x)), dot(b, uUp));   // x right, y up
  float r = length(p);
  if (uFx == 1) {
    float a = r / uRim;
    float k = r < 1e-5 ? BEND / tan(BEND) : tan(min(a, 1.0) * BEND) / tan(BEND) / a;
    vec2 uv = p * k / (2.0 * uHalf) + 0.5;
    bool inside = all(greaterThanEqual(uv, vec2(0.0))) && all(lessThanEqual(uv, vec2(1.0)));
    return inside ? upright(uv) * smoothstep(1.0, 0.99, a) : vec3(0.0);
  }
  float t = (atan(p.x, p.y) + uSpin) / PI;
  t -= 2.0 * floor((t + 1.0) / 2.0);
  float a = abs(t);
  float side = a <= 0.5 ? a : 0.5 - (a - 0.5) * 0.56;
  vec2 uv = vec2(0.5 + (t < 0.0 ? -side : side), 2.0 / PI * atan(r / uPlanet) / uTall);
  float seam = 0.5 * smoothstep(0.72, 1.0, a);
  return mix(upright(uv), upright(vec2(1.0 - uv.x, uv.y)), seam);
}
vec3 slice(vec2 rg, float z) {
  vec2 tile = vec2(mod(z, uGrid.x), floor(z / uGrid.x));
  return texture(uLut, (tile * uSize + rg + 0.5) / (uGrid * uSize)).rgb;
}
void main() {
  vec3 c = scene();
  vec3 p = clamp((c - uMin) / (uMax - uMin), 0.0, 1.0) * (uSize - 1.0);
  float z = min(floor(p.b), uSize - 2.0);
  vec3 graded = mix(slice(p.rg, z), slice(p.rg, z + 1.0), p.b - z);
  fragColor = vec4(mix(c, graded, uStrength), 1.0);
}"""
    }
}
