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
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Slow motion straight on the camera hardware. CameraX only offers it when a phone fills in every official form, and
 * many phones that can do it do not.
 *
 * Until the button is pressed this shows an ordinary picture, which every camera exposes and focuses well. Only for the
 * recording itself does the camera change into its high-speed session, and back again afterwards. Everything runs on its
 * own thread; callbacks arrive on the main thread.
 */
class SlowCamera(
    private val context: Context, private val view: TextureView, private val speed: Speed,
    private val onReady: () -> Unit,
    /** The camera cannot be used at all. */
    private val onFail: (String) -> Unit,
    /** This speed is not possible; the camera may need a moment to recover. */
    private val onRefused: (String) -> Unit,
    private val onLight: (Int, Long) -> Unit,
) {
    /** [burst] means the special high-speed session; otherwise an ordinary one at a high frame rate. */
    data class Speed(val camera: String, val fps: Int, val size: Size, val burst: Boolean, val range: Range<Int>, val play: Int = 30)

    private val manager = context.getSystemService(CameraManager::class.java)
    private var traits: CameraCharacteristics? = null
    private val thread = HandlerThread("SlowCamera").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var preview: Surface? = null
    private var recorder: MediaRecorder? = null
    private var file: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var zoom = 1f
    private var torch = false
    private var tries = 0
    @Volatile private var closed = false

    /** True from the change into the high-speed session until the change back. */
    private var fast = false
    private var started: ((String?) -> Unit)? = null
    private var frames = 0
    @Volatile private var shown = 0

    // Light. Some phones do not adjust it in the high-speed session, so if the recording turns out much darker than the
    // ordinary picture just before, it is set by hand, and if that is ignored, asked for with the brightness control.
    private enum class Light { AUTO, MANUAL, BOOST }
    private var light = Light.AUTO
    private var iso = 100
    private var exposure = 1_000_000L
    private var calmTotal = 0.0
    private var ownIso = 400
    private var ownExposure = 1_000_000L
    private var checks = 0
    private var ignored = 0
    private var changes = 0
    private var looks = 0

    fun open() {
        if (view.isAvailable) handler.post(::connect)
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                handler.post(::connect)
            }

            override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureDestroyed(t: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(t: SurfaceTexture) {
                shown++
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connect() {
        if (closed || device != null) return
        try {
            traits = manager.getCameraCharacteristics(speed.camera)
            manager.openCamera(speed.camera, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (closed) {
                        d.close()
                        return
                    }
                    device = d
                    calm()
                }

                override fun onDisconnected(d: CameraDevice) = lost(d, "camera was taken away")
                override fun onError(d: CameraDevice, error: Int) = lost(d, "camera error $error")
            }, handler)
        } catch (e: Exception) {
            retry(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun lost(d: CameraDevice, why: String) {
        d.close()
        if (device !== d && device != null) return
        device = null
        session = null
        if (fast) refuse(why) else retry(why)
    }

    /** The camera may need a moment: to be let go by the normal view, or to restart after a crash. */
    private fun retry(why: String) {
        if (closed) return
        Log.w(TAG, "$speed: $why, try $tries")
        // Start over with a fresh connection; a camera that stumbled once seldom recovers in the same one.
        session = null
        device?.close()
        device = null
        if (tries++ < 20) handler.postDelayed(::connect, 400)
        else main.post { if (!closed) onFail(why) }
    }

    /** The high-speed session did not work out. */
    private fun refuse(why: String) {
        if (!fast) return
        Log.w(TAG, "$speed refused: $why")
        fast = false
        // What was filmed before the camera gave up is worth keeping.
        finish(keep = frames > 60)
        started = null
        main.post { if (!closed) onRefused(why) }
    }

    private fun show(): Surface? {
        preview?.let { return it }
        val texture = view.surfaceTexture ?: return null
        texture.setDefaultBufferSize(speed.size.width, speed.size.height)
        return Surface(texture).also { preview = it }
    }

    /** The ordinary picture. */
    private fun calm() {
        val d = device ?: return
        val s = show() ?: return retry("no screen")
        try {
            @Suppress("DEPRECATION")
            d.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(c: CameraCaptureSession) {
                    if (closed || fast) return
                    session = c
                    tries = 0
                    again()
                    main.post { if (!closed) onReady() }
                }

                override fun onConfigureFailed(c: CameraCaptureSession) = retry("picture not accepted")
            }, handler)
        } catch (e: Exception) {
            retry(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun prepare(turn: Int, fd: ParcelFileDescriptor): MediaRecorder {
        @Suppress("DEPRECATION")
        val r = MediaRecorder()
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setOutputFile(fd.fileDescriptor)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        r.setVideoSize(speed.size.width, speed.size.height)
        r.setVideoEncodingBitRate(rate(speed))
        r.setVideoFrameRate(speed.play)
        r.setCaptureRate(speed.fps.toDouble())
        r.setOrientationHint(turn)
        r.prepare()
        return r
    }

    private fun repeat() {
        val d = device ?: return
        val s = session ?: return
        val b = d.createCaptureRequest(if (fast) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(preview ?: return)
        if (fast) b.addTarget(recorder?.surface ?: return)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        if (fast) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, speed.range)
        if (fast && light == Light.MANUAL) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, ownIso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ownExposure)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / speed.fps)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            val most = traits?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.upper ?: 0
            if (fast && light == Light.BOOST && most > 0) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, most)
        }
        if (torch) b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        traits?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a ->
            val w = (a.width() / zoom).toInt()
            val h = (a.height() / zoom).toInt()
            val x = (a.width() - w) / 2
            val y = (a.height() - h) / 2
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(x, y, x + w, y + h))
        }
        val results = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(c: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
                // Not compared with [c]: for high-speed sessions Android reports an inner session of its own here, and
                // treating that as a stranger's is what made good recordings look as if they had no pictures.
                if (s !== session) return
                frames++
                // Reading every one of 240 results a second would only keep the phone busy.
                if (fast && frames % 8 != 1) return
                iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
                exposure = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
                if (!fast) calmTotal = iso.toDouble() * exposure
                onLight(iso, exposure)
            }
        }
        if (s is CameraConstrainedHighSpeedCaptureSession) {
            s.setRepeatingBurst(s.createHighSpeedRequestList(b.build()), results, handler)
        } else {
            s.setRepeatingRequest(b.build(), results, handler)
        }
    }

    private fun again() = try {
        if (closed) Unit else repeat()
    } catch (e: Exception) {
        Log.w(TAG, "settings", e)
        Unit
    }

    fun setZoom(value: Float) {
        zoom = value.coerceAtLeast(1f)
        // New settings interrupt a fast recording for a moment, so a pinch sends only a few of them.
        handler.removeCallbacks(zoomed)
        handler.postDelayed(zoomed, if (fast) 150 else 0)
    }

    private val zoomed = Runnable { again() }

    fun setTorch(on: Boolean) {
        torch = on
        handler.post(::again)
    }

    /**
     * Changes into the high-speed session and records. [held] is how the phone is held, as a Surface rotation. [done]
     * gets null once it is running; a speed the camera refuses is reported to onRefused instead.
     */
    fun record(held: Int, done: (error: String?) -> Unit) = handler.post {
        val d = device
        val s = show()
        if (d == null || s == null || fast) {
            main.post { done("camera is not ready") }
            return@post
        }
        try {
            val sensor = traits?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val front = traits?.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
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
            recorder = prepare(turn, fd)
        } catch (e: Exception) {
            Log.e(TAG, "record", e)
            finish(keep = false)
            main.post { done(e.message ?: e.javaClass.simpleName) }
            return@post
        }
        val into = recorder?.surface ?: return@post
        fast = true
        started = done
        light = known(speed)
        checks = 0
        ignored = 0
        changes = 0
        looks = 0
        seed()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(c: CameraCaptureSession) {
                if (closed || !fast) return
                session = c
                frames = 0
                val before = shown
                try {
                    recorder?.start()
                    repeat()
                } catch (e: Exception) {
                    back(e.message ?: e.javaClass.simpleName)
                    return
                }
                val go = started
                started = null
                main.post { go?.invoke(null) }
                main.postDelayed(watch, 400)
                // Some cameras accept everything and then send nothing.
                handler.postDelayed({ if (fast && c === session && frames == 0 && shown - before < 5) back("no pictures") }, 4000)
            }

            override fun onConfigureFailed(c: CameraCaptureSession) = back("not accepted by the camera")

            override fun onReady(c: CameraCaptureSession) {
                ending?.invoke()
            }
        }
        try {
            session = null
            @Suppress("DEPRECATION")
            if (speed.burst) d.createConstrainedHighSpeedCaptureSession(listOf(s, into), callback, handler)
            else d.createCaptureSession(listOf(s, into), callback, handler)
        } catch (e: Exception) {
            back(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Refused while the camera itself is still alive. */
    private fun back(why: String) {
        val alive = fast
        refuse(why)
        if (alive && !closed) calm()
    }

    fun stopRecording(done: (saved: Boolean) -> Unit) = handler.post {
        if (!fast) {
            main.post { done(false) }
            return@post
        }
        // The recorder may only be closed once the camera has stopped filling it; otherwise some phones hang.
        ending = {
            ending = null
            val lost = !fast
            val seen = frames
            val ok = finish(keep = true)
            Log.i(TAG, "$speed: $seen frames, saved $ok")
            if (ok && !lost) forgive(context, speed)
            fast = false
            if (device != null) calm()
            main.post { done(ok) }
        }
        try {
            session?.stopRepeating()
        } catch (e: Exception) {
            Log.w(TAG, "stop", e)
        }
        handler.postDelayed({ ending?.invoke() }, 800)
    }

    private var ending: (() -> Unit)? = null

    /** Stopping a recorder that got no pictures can block for good on some phones, so it gets a thread and a time limit. */
    private fun halt(r: MediaRecorder): Boolean {
        val latch = CountDownLatch(1)
        var fine = false
        Thread {
            try {
                r.stop()
                fine = true
            } catch (e: RuntimeException) {
                // Nothing was recorded, usually because it was stopped right away.
                Log.i(TAG, "recorder: ${e.message}")
            }
            r.release()
            latch.countDown()
        }.start()
        if (!latch.await(4, TimeUnit.SECONDS)) Log.w(TAG, "the recorder does not stop")
        return latch.count == 0L && fine
    }

    private fun finish(keep: Boolean): Boolean {
        val r = recorder
        recorder = null
        var ok = r != null && halt(r) && keep
        try {
            file?.close()
        } catch (e: java.io.IOException) {
            ok = false
        }
        file = null
        uri?.let {
            if (ok) ok = plays(it)
            if (ok) context.contentResolver.update(it, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            else context.contentResolver.delete(it, null, null)
        }
        uri = null
        return ok
    }

    /** A recorder can end without complaint and still have written no pictures. */
    private fun plays(video: Uri): Boolean = try {
        val m = MediaMetadataRetriever()
        m.setDataSource(context, video)
        val length = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        m.release()
        length > 0
    } catch (e: Exception) {
        Log.w(TAG, "check", e)
        false
    }

    // ---------------------------------------------------------------- light while recording

    private val longest = 980_000_000L / speed.fps
    private val isoTop get() = minOf(traits?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.upper ?: 3200, 12800)

    /** The light the ordinary picture needed, as far as it is possible at this speed. */
    private fun wanted() = minOf(calmTotal, isoTop.toDouble() * longest)

    private fun split(total: Double) {
        ownExposure = (total / 100).toLong().coerceIn(50_000L, longest)
        ownIso = (total / ownExposure).toInt().coerceIn(100, maxOf(100, isoTop))
    }

    private fun seed() = split(wanted())

    private val watch: Runnable = object : Runnable {
        override fun run() {
            if (closed || !fast) return
            val small = view.getBitmap(24, 24)
            if (small != null) {
                val px = IntArray(576)
                small.getPixels(px, 0, 24, 0, 0, 24, 24)
                small.recycle()
                val bright = px.sumOf { luma(it).toDouble() }.toFloat() / px.size
                handler.post { judge(bright) }
            }
            // Reading the screen back costs time that the recording needs: often at first, then hardly ever.
            main.postDelayed(this, if (++looks < 8) 400 else 2500)
        }
    }

    private fun judge(bright: Float) {
        if (closed || !fast || session == null || frames == 0) return
        val now = iso.toDouble() * exposure
        when (light) {
            Light.AUTO -> {
                if (bright > 0.2f || now > 0.35 * wanted()) {
                    checks = 0
                    return
                }
                if (++checks < 2) return
                light = Light.MANUAL
                seed()
                checks = 0
                Log.i(TAG, "slow motion is dark ($bright, ISO $iso, ${exposure / 1000} us): setting ISO $ownIso, ${ownExposure / 1000} us")
                again()
            }
            Light.MANUAL -> {
                if (now < 0.35 * ownIso * ownExposure && bright < 0.2f) {
                    if (++ignored >= 4) {
                        Log.i(TAG, "slow motion ignores our exposure")
                        light = Light.BOOST
                        remember(speed, light)
                        again()
                    }
                    return
                }
                ignored = 0
                remember(speed, light)
                // Our own exposure meter, with the eye's response in mind.
                val wish = (0.42f / bright.coerceAtLeast(0.02f)).let { it * it }.coerceIn(0.5f, 2.5f)
                // Every change makes the recording stumble, so the light is set in the first moments and then left alone.
                if (wish in 0.75f..1.35f || changes >= 3) return
                changes++
                val before = ownIso to ownExposure
                split((ownIso.toDouble() * ownExposure * wish).coerceIn(100.0 * 50_000, isoTop.toDouble() * longest))
                if (before != ownIso to ownExposure) again()
            }
            Light.BOOST -> Unit
        }
    }

    private fun store() = context.getSharedPreferences("slow", Context.MODE_PRIVATE)

    private fun known(s: Speed): Light {
        val name = store().getString("light ${key(s)}", null)
        return Light.values().firstOrNull { it.name == name } ?: Light.AUTO
    }

    private fun remember(s: Speed, l: Light) {
        if (known(s) != l) store().edit().putString("light ${key(s)}", l.name).apply()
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

        private fun key(s: Speed) = "${s.camera}/${s.fps}/${s.size.height}"

        /**
         * The recorder writes the slowed-down film, and the rate counts for a second of that film. Recording at 240 frames
         * fills eight such seconds in one, so the rate has to fall with the speed, or the phone cannot keep up.
         */
        fun rate(s: Speed): Int {
            val film = if (s.size.height >= 1080) 24_000_000L else 12_000_000L
            return minOf(film, MOST * s.play / s.fps).toInt()
        }

        /** What phones can encode and store in a real second. */
        private const val MOST = 110_000_000L

        /** Speeds that failed here twice are not offered again, because one can take the phone's whole camera down for a while. */
        fun refused(context: Context, s: Speed): Boolean =
            (Build.MODEL.startsWith("NX659J") && s.fps >= 480) ||
                context.getSharedPreferences("slow", Context.MODE_PRIVATE).getInt("errors ${key(s)}", 0) >= 2

        fun refuse(context: Context, s: Speed) =
            context.getSharedPreferences("slow", Context.MODE_PRIVATE).let {
                it.edit().putInt("errors ${key(s)}", it.getInt("errors ${key(s)}", 0) + 1).apply()
            }

        fun forgive(context: Context, s: Speed) =
            context.getSharedPreferences("slow", Context.MODE_PRIVATE).edit().remove("errors ${key(s)}").apply()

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
                // The 60 is a trap: emulators refuse it, which shows whether the way back works.
                return listOf(
                    Speed(camera, 30, plain.last(), false, usual.maxByOrNull { it.lower } ?: Range(15, 30), play = 15),
                    Speed(camera, 60, plain.last(), true, Range(60, 60)),
                )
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
