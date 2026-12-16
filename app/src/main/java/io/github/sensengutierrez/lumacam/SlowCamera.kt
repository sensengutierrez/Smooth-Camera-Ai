package io.github.sensengutierrez.lumacam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaCodec
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Slow motion straight on the camera hardware. CameraX only offers it when a phone fills in every official form, and
 * many phones that can do it do not. Everything here runs on its own thread; callbacks arrive on the main thread.
 */
class SlowCamera(
    private val context: Context, private val view: TextureView, private val speed: Speed,
    private val onReady: () -> Unit, private val onFail: (String) -> Unit, private val onLight: (Int, Long) -> Unit,
) {
    /** [burst] means the special high-speed session; otherwise an ordinary one at a high frame rate. */
    data class Speed(val camera: String, val fps: Int, val size: Size, val burst: Boolean, val range: Range<Int>, val play: Int = 30) {
        val slower get() = fps / play
    }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val traits = manager.getCameraCharacteristics(speed.camera)
    private val thread = HandlerThread("SlowCamera").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var preview: Surface? = null
    private var input: Surface? = null
    private var recorder: MediaRecorder? = null
    private var file: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var zoom = 1f
    private var torch = false
    private var tries = 0
    private var closed = false

    fun open() {
        if (view.isAvailable) handler.post(::connect)
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                handler.post(::connect)
            }

            override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureDestroyed(t: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(t: SurfaceTexture) = Unit
        }
    }

    private fun fail(why: String) {
        if (closed) return
        Log.w(TAG, "$speed: $why")
        main.post { if (!closed) onFail(why) }
    }

    @SuppressLint("MissingPermission")
    private fun connect() {
        if (closed || device != null) return
        try {
            manager.openCamera(speed.camera, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (closed) {
                        d.close()
                        return
                    }
                    device = d
                    configure(d)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    device = null
                    again("camera was taken away")
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    device = null
                    again("camera error $error")
                }
            }, handler)
        } catch (e: Exception) {
            again(e.message ?: e.javaClass.simpleName)
        }
    }

    /** The normal camera may need a moment to let go. */
    private fun again(why: String) {
        if (closed) return
        if (tries++ < 6) handler.postDelayed(::connect, 350) else fail(why)
    }

    private fun configure(d: CameraDevice) {
        try {
            val texture = view.surfaceTexture ?: return again("no screen")
            texture.setDefaultBufferSize(speed.size.width, speed.size.height)
            val show = Surface(texture)
            preview = show
            val into = MediaCodec.createPersistentInputSurface()
            input = into
            // A recorder that is prepared once and thrown away gives the surface its size.
            val dummy = File(context.cacheDir, "slow.tmp")
            prepare(into, 0) { it.setOutputFile(dummy.path) }.release()
            dummy.delete()
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed) return
                    session = s
                    try {
                        repeat()
                        main.post { if (!closed) onReady() }
                    } catch (e: Exception) {
                        fail(e.message ?: "could not start")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) = fail("not accepted by the camera")
            }
            @Suppress("DEPRECATION")
            if (speed.burst) d.createConstrainedHighSpeedCaptureSession(listOf(show, into), callback, handler)
            else d.createCaptureSession(listOf(show, into), callback, handler)
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun prepare(into: Surface, turn: Int, output: (MediaRecorder) -> Unit): MediaRecorder {
        @Suppress("DEPRECATION")
        val r = MediaRecorder()
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        output(r)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        r.setVideoSize(speed.size.width, speed.size.height)
        // Many frames a second share the rate, so it has to rise with the speed.
        val rate = if (speed.size.height >= 1080) 20_000_000L else 12_000_000L
        r.setVideoEncodingBitRate((rate * speed.fps / 60).coerceIn(rate, 80_000_000L).toInt())
        r.setVideoFrameRate(speed.play)
        r.setCaptureRate(speed.fps.toDouble())
        r.setOrientationHint(turn)
        r.setInputSurface(into)
        r.prepare()
        return r
    }

    private fun repeat() {
        val d = device ?: return
        val s = session ?: return
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        b.addTarget(preview ?: return)
        if (recorder != null) b.addTarget(input ?: return)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, speed.range)
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        if (torch) b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        traits.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a ->
            val w = (a.width() / zoom).toInt()
            val h = (a.height() / zoom).toInt()
            val x = (a.width() - w) / 2
            val y = (a.height() - h) / 2
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(x, y, x + w, y + h))
        }
        val watch = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
                onLight(r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return, r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return)
            }
        }
        if (s is CameraConstrainedHighSpeedCaptureSession) {
            s.setRepeatingBurst(s.createHighSpeedRequestList(b.build()), watch, handler)
        } else {
            s.setRepeatingRequest(b.build(), watch, handler)
        }
    }

    private fun refresh() = handler.post {
        try {
            if (!closed) repeat()
        } catch (e: Exception) {
            Log.w(TAG, "settings", e)
        }
    }

    fun setZoom(value: Float) {
        zoom = value.coerceAtLeast(1f)
        refresh()
    }

    fun setTorch(on: Boolean) {
        torch = on
        refresh()
    }

    /** [held] is how the phone is held, as one of the Surface rotations. */
    fun record(held: Int, done: (error: String?) -> Unit) = handler.post {
        try {
            val sensor = traits.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val front = traits.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
            val turn = (sensor + (if (front) held * 90 else -held * 90) + 360) % 360
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "SLOW_${PhotoSaver.stamp()}.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, PhotoSaver.FOLDER)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val target = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("storage is not available")
            uri = target
            val fd = context.contentResolver.openFileDescriptor(target, "rw") ?: throw IllegalStateException("cannot write")
            file = fd
            val r = prepare(input ?: throw IllegalStateException("camera is closed"), turn) { it.setOutputFile(fd.fileDescriptor) }
            recorder = r
            r.start()
            repeat()
            main.post { done(null) }
        } catch (e: Exception) {
            Log.e(TAG, "record", e)
            finish(keep = false)
            main.post { done(e.message ?: e.javaClass.simpleName) }
        }
    }

    fun stopRecording(done: (saved: Boolean) -> Unit) = handler.post {
        val ok = finish(keep = true)
        try {
            if (!closed) repeat()
        } catch (e: Exception) {
            Log.w(TAG, "back to preview", e)
        }
        main.post { done(ok) }
    }

    private fun finish(keep: Boolean): Boolean {
        val r = recorder
        recorder = null
        var ok = keep && r != null
        try {
            r?.stop()
        } catch (e: RuntimeException) {
            // Nothing was recorded, usually because it was stopped right away.
            ok = false
        }
        r?.release()
        file?.close()
        file = null
        uri?.let {
            if (ok) context.contentResolver.update(it, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            else context.contentResolver.delete(it, null, null)
        }
        uri = null
        return ok
    }

    /** Waits until the camera is free again, so that the normal camera can have it. */
    fun close() {
        view.surfaceTextureListener = null
        val latch = CountDownLatch(1)
        handler.post {
            closed = true
            try {
                if (recorder != null) finish(keep = true)
                session?.close()
                device?.close()
                preview?.release()
                input?.release()
            } catch (e: Exception) {
                Log.w(TAG, "close", e)
            }
            session = null
            device = null
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "LumaCam"

        /** The speeds worth trying for [camera], slowest first, each with its best picture size. */
        fun speeds(context: Context, camera: String, testing: Boolean = false): List<Speed> {
            val c = try {
                context.getSystemService(CameraManager::class.java).getCameraCharacteristics(camera)
            } catch (e: Exception) {
                return emptyList()
            }
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
            val found = sortedMapOf<Int, Speed>()
            val sizes = (map.highSpeedVideoSizes ?: emptyArray())
                .filter { it.width * 9 == it.height * 16 && it.height in 720..1080 }.sortedByDescending { it.height }
            for (s in sizes) for (r in map.getHighSpeedVideoFpsRangesFor(s)) {
                if (r.lower == r.upper && r.upper >= 60) found.putIfAbsent(r.upper, Speed(camera, r.upper, s, true, r))
            }
            // An ordinary session at 60 (some phones: 120) frames also gives slow motion.
            val usual = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
            val plain = (map.getOutputSizes(MediaRecorder::class.java) ?: emptyArray())
                .filter { it.width * 9 == it.height * 16 && it.height in 720..1080 }.sortedByDescending { it.height }
            for (r in usual.sortedByDescending { it.lower }) {
                if (r.upper < 60) continue
                val size = plain.firstOrNull { map.getOutputMinFrameDuration(MediaRecorder::class.java, it) <= 1_050_000_000L / r.upper }
                    ?: continue
                found.putIfAbsent(r.upper, Speed(camera, r.upper, size, false, r))
            }
            if (testing && found.isEmpty() && plain.isNotEmpty()) {
                return listOf(Speed(camera, 30, plain.last(), false, usual.maxByOrNull { it.lower } ?: Range(15, 30), play = 15))
            }
            return found.values.toList()
        }

        /** For the lens info: what the camera says about fast frame rates. */
        fun describe(context: Context, camera: String): String {
            val c = try {
                context.getSystemService(CameraManager::class.java).getCameraCharacteristics(camera)
            } catch (e: Exception) {
                return "camera $camera: ?"
            }
            val usual = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.maxOfOrNull { it.upper }
            val fast = speeds(context, camera).joinToString { "${it.fps}@${it.size.height}p${if (it.burst) "" else "*"}" }
            return "camera $camera: ${fast.ifEmpty { "none" }} (usual max $usual)"
        }
    }
}
