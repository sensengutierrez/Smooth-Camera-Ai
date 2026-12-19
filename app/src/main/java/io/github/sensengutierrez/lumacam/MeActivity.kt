package io.github.sensengutierrez.lumacam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * Takes the picture of a person who is to be put into a world. A small window shows them in it already, live. On a
 * stick the arm and the half body are fine; without one the phone stands somewhere, tells the person where to stand,
 * and shoots by itself when all of them is in the picture. From one hand, the phone is tilted from the face to the feet
 * and [BodyStrip] joins what it sees to a whole person.
 */
class MeActivity : ComponentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private val finder = LiveMask()
    private lateinit var prefs: Prefs
    private lateinit var voice: Voice
    private lateinit var view: PreviewView
    private lateinit var world: AddActivity.Board
    private lateinit var status: TextView
    private lateinit var big: TextView
    private val wayBtns = ArrayList<Pair<Int, TextView>>()

    /** The tilt from face to feet, while it goes on. Belongs to [io]. */
    @Volatile private var strip: BodyStrip? = null
    private lateinit var attitude: Attitude
    private var tiltSince = 0L
    private var lastTilt = 0f
    private var lastAt = 0L
    private var lastTaken = 0f
    private var feet = 0
    private lateinit var shutter: ShutterButton
    private lateinit var turned: OrientationEventListener
    private var provider: ProcessCameraProvider? = null
    private var capture: ImageCapture? = null
    private var bound = emptyArray<androidx.camera.core.UseCase>()
    private var selfie = true
    private var held = Surface.ROTATION_0

    /** Waiting for the person to stand well; only without a stick. */
    private var armedAt = 0L

    /** The world is taken after this; the person is cut out here already, so that a failure shows in time. */
    private val first by lazy { intent.getBooleanExtra("first", false) }
    private var fineSince = 0L
    private var count = 0
    private var taking = false
    @Volatile private var looking = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        voice = Voice(this, prefs).apply { onProblem = ::toast }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            toast("LumaCam needs the camera permission")
            return finish()
        }
        val root = column().apply { fitsSystemWindows = true; setBackgroundColor(INK) }
        val top = row().apply { setPadding(dp(8), dp(4), dp(8), dp(4)) }
        top.addView(pill("Back") { finish() }, lp(WRAP, dp(44), margin = dp(3)))
        top.addView(View(this), lp(0, 1, 1f))
        val voiceBtn = pill("") {}
        fun showVoice() { voiceBtn.text = "Voice: ${Voice.NAMES[prefs.voice]}" }
        showVoice()
        voiceBtn.setOnClickListener {
            prefs.voice = (prefs.voice + 1) % 3
            showVoice()
            voice.choose()
            if (prefs.voice > 0) {
                voice.showVolume()
                voice.tell(intro())
            }
        }
        top.addView(voiceBtn, lp(WRAP, dp(44), margin = dp(3)))
        top.addView(
            if (first) pill("Skip selfie") { setResult(RESULT_OK, Intent().putExtra("skip", true)); finish() }
            else pill("Gallery") { setResult(RESULT_OK, Intent().putExtra("gallery", true)); finish() },
            lp(WRAP, dp(44), margin = dp(3)),
        )
        root.addView(top, lp(MATCH, WRAP))

        val stage = FrameLayout(this)
        view = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        stage.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        world = AddActivity.Board(this).apply { contentDescription = "You in the world"; isEnabled = false }
        stage.addView(world, FrameLayout.LayoutParams(dp(128), dp(160), Gravity.TOP or Gravity.END).apply { setMargins(dp(10), dp(10), dp(10), 0) })
        big = label("", 120f).apply { gravity = Gravity.CENTER; setShadowLayer(24f, 0f, 0f, 0xB0000000.toInt()) }
        stage.addView(big, FrameLayout.LayoutParams(MATCH, MATCH))
        status = label("", 15f).apply { background = glass(20); gravity = Gravity.CENTER; setPadding(dp(16), dp(9), dp(16), dp(9)) }
        stage.addView(status, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(12), 0, dp(12), dp(12)) })
        root.addView(stage, lp(MATCH, 0, 1f))

        val ways = row().apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(8), dp(8), 0) }
        attitude = Attitude(this)
        if (prefs.meWay == 2 && !canTilt()) prefs.meWay = 0
        for ((way, name) in listOf(2 to "One hand", 1 to "On a stick", 0 to "Standing")) {
            if (way == 2 && !canTilt()) continue
            val b = pill(name) { setWay(way) }
            wayBtns += way to b
            ways.addView(b, lp(0, dp(44), 1f, dp(3)))
        }
        root.addView(ways, lp(MATCH, WRAP))
        val bottom = row().apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(8), dp(8), dp(14)) }
        shutter = ShutterButton(this).apply { contentDescription = "Take my photo"; setOnClickListener { press() } }
        bottom.addView(View(this), lp(0, 1, 1f))
        bottom.addView(shutter, lp(dp(72), dp(72)))
        val side = FrameLayout(this)
        side.addView(pill("Switch") { selfie = !selfie; calm(); bind() }.apply { contentDescription = "Switch camera" }, FrameLayout.LayoutParams(WRAP, dp(44), Gravity.CENTER))
        bottom.addView(side, lp(0, dp(72), 1f))
        root.addView(bottom, lp(MATCH, WRAP))
        setContentView(root)
        showWay()

        turned = object : OrientationEventListener(this) {
            override fun onOrientationChanged(a: Int) {
                if (a == ORIENTATION_UNKNOWN) return
                held = when (a) {
                    in 60..120 -> Surface.ROTATION_270
                    in 150..210 -> Surface.ROTATION_180
                    in 240..300 -> Surface.ROTATION_90
                    in 0..30, in 330..359 -> Surface.ROTATION_0
                    else -> return
                }
                capture?.targetRotation = held
            }
        }
        if (first) world.visibility = View.GONE else io.execute {
            val small = try {
                val uri = Uri.parse(intent.getStringExtra("uri"))
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, i, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val k = 560f / maxOf(i.size.width, i.size.height)
                    if (k < 1) d.setTargetSize((i.size.width * k).toInt(), (i.size.height * k).toInt())
                }
            } catch (e: Throwable) {
                null
            }
            runOnUiThread {
                if (small == null) world.visibility = View.GONE else {
                    // The window has the shape of the picture.
                    val long = dp(168).toFloat() / maxOf(small.width, small.height)
                    world.layoutParams = world.layoutParams.apply { width = (small.width * long).toInt(); height = (small.height * long).toInt() }
                    world.setBase(small, intent.getStringExtra("name") ?: "")
                }
            }
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isDestroyed) return@addListener
            try {
                provider = future.get()
                bind()
            } catch (e: Exception) {
                Log.e("LumaCam", "me", e)
                toast("The camera did not start")
            }
        }, ContextCompat.getMainExecutor(this))
        voice.tell(intro())
    }

    private fun canTilt() = attitude.available || Ai.pretend

    private fun intro() = when (prefs.meWay) {
        2 -> "Hold the phone up high, look down at it, and press the button."
        1 -> "Hold the stick out and press the button."
        else -> "Put the phone down, press the button, then step back."
    }

    private fun setWay(way: Int) {
        if (taking) return
        prefs.meWay = way
        calm()
        showWay()
        voice.tell(intro())
    }

    private fun showWay() {
        for ((way, b) in wayBtns) b.highlight(way == prefs.meWay)
        status.text = intro()
    }

    private fun bind() {
        val p = provider ?: return
        val wanted = if (selfie) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val lens = if (p.hasCamera(wanted)) wanted else if (p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val shape = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        val preview = Preview.Builder().setResolutionSelector(shape.build()).build().apply { surfaceProvider = view.surfaceProvider }
        val photo = ImageCapture.Builder().setResolutionSelector(shape.build()).setTargetRotation(held)
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
        val small = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
        val frames = ImageAnalysis.Builder().setResolutionSelector(small).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).setOutputImageRotationEnabled(true).build()
        frames.setAnalyzer(io, ::look)
        try {
            // Only its own: the provider is shared with the main screen, whose camera has to come back afterwards.
            p.unbind(*bound)
            bound = arrayOf(preview, photo, frames)
            p.bindToLifecycle(this, lens, *bound)
            capture = photo
        } catch (e: Exception) {
            Log.e("LumaCam", "me", e)
            toast("The camera did not start")
        }
    }

    /** One small frame: where is the person, and how would they look in the world? */
    private fun look(image: ImageProxy) {
        if (looking || taking) return image.close()
        looking = true
        val bmp: Bitmap
        try {
            val full = image.toBitmap()
            strip?.let { tilt(it, full, image.imageInfo.timestamp) }
            val k = 640f / maxOf(full.width, full.height)
            bmp = if (k >= 1) full else Bitmap.createScaledBitmap(full, (full.width * k).toInt(), (full.height * k).toInt(), true).also { full.recycle() }
        } catch (e: RuntimeException) {
            looking = false
            return
        } finally {
            image.close()
        }
        val w = bmp.width
        val h = bmp.height
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        bmp.copyPixelsToBuffer(buf)
        buf.rewind()
        finder.find(buf, w, h, false, LATER) { mask ->
            val stand = mask?.let { Stand.of(it) }
            val cut = if (mask == null || stand == null || first) null else try {
                val x0 = (stand.left * w).toInt()
                val y0 = (stand.top * h).toInt()
                val cw = ((stand.right - stand.left) * w).toInt().coerceIn(1, w - x0)
                val ch = ((stand.bottom - stand.top) * h).toInt().coerceIn(1, h - y0)
                val px = IntArray(cw * ch)
                bmp.getPixels(px, 0, cw, x0, y0, cw, ch)
                for (i in px.indices) {
                    val a = smooth(0.35f, 0.75f, mask.at(x0 + i % cw, y0 + i / cw, w, h))
                    px[i] = px[i] and 0xFFFFFF or ((a * 255).toInt() shl 24)
                }
                Cutter.Sticker(Figure.of(ArrayPix(cw, ch, px), x0, y0, w, h, FloatArray(3), seen = seenNow()))
            } catch (e: RuntimeException) {
                null
            }
            bmp.recycle()
            runOnUiThread {
                looking = false
                if (isDestroyed || taking) {
                    cut?.recycle()
                    return@runOnUiThread
                }
                if (!first) world.live(cut)
                if (strip != null) {
                    // The lower end of somebody, not an arm: the feet are in.
                    feet = if (stand != null && !stand.cropped && stand.bottom > 0.4f) feet + 1 else 0
                } else follow(stand)
            }
        }
    }

    /** Guides a person who stands away from the phone, and counts down when they stand well. */
    private fun follow(s: Stand?) {
        if (armedAt == 0L || count > 0) return
        val now = SystemClock.elapsedRealtime()
        val text = Stand.advice(s)
        status.text = text
        voice.status(text, 5000)
        val fine = text == Stand.GOOD
        if (!fine) fineSince = 0L else if (fineSince == 0L) fineSince = now
        // Nobody should have to wait forever in a small room.
        if ((fine && now - fineSince > 1600) || (s != null && now - armedAt > 25_000)) {
            armedAt = 0L
            count = 3
            tick()
        }
    }

    private fun press() {
        if (taking || capture == null) return
        if (strip != null) return endTilt()
        if (count > 0 || armedAt > 0) {
            // A press during the count shoots now: the person is ready.
            big.removeCallbacks(next)
            armedAt = 0L
            count = 0
            tick()
            return
        }
        if (prefs.meWay > 0) {
            count = 3
            tick()
        } else {
            armedAt = SystemClock.elapsedRealtime()
            fineSince = 0L
            shutter.recording = true
            status.text = "Step into the picture"
        }
    }

    private val next = Runnable {
        count--
        tick()
    }

    private fun tick() {
        shutter.recording = count > 0
        if (count <= 0) {
            big.text = ""
            take()
            return
        }
        status.text = "Look at the camera"
        big.text = count.toString()
        voice.tell(count.toString())
        big.postDelayed(next, 1000)
    }

    private fun startTilt() {
        val cam = try {
            provider?.getCameraInfo(if (selfie) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA)
                ?.let { androidx.camera.camera2.interop.Camera2CameraInfo.from(it) }
        } catch (e: IllegalArgumentException) {
            null
        }
        val focal = cam?.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val size = cam?.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val long = (if (focal == null || size == null) 0.69f else maxOf(size.width, size.height) / 2 / focal).coerceIn(0.4f, 1.3f)
        Log.i("LumaCam", "body: view $long")
        feet = 0
        tiltSince = SystemClock.elapsedRealtime()
        lastAt = 0L
        shutter.recording = true
        status.text = TILT
        voice.tell(TILT)
        strip = BodyStrip(long * 0.75f, long)
    }

    /** One frame of the tilt, on [io]. */
    private fun tilt(s: BodyStrip, full: Bitmap, time: Long) {
        val since = (SystemClock.elapsedRealtime() - tiltSince) / 1000f
        val phone = if (Ai.pretend) pretended(since) else Quat.matrix(attitude.at(time) ?: return).let { if (selfie) BodyStrip.front(it) else it }
        val angle = s.angle(phone)
        val dt = (time - lastAt) / 1e9f
        val rate = if (lastAt == 0L || dt <= 0) 0f else Math.toDegrees((kotlin.math.abs(angle - lastTilt) / dt).toDouble()).toFloat()
        lastTilt = angle
        lastAt = time
        val fast = rate > 45
        if (s.frames == 0 || (!fast && kotlin.math.abs(angle - lastTaken) > STEP)) {
            lastTaken = angle
            val pix = ArrayPix(full.width, full.height)
            BitmapPix(full).read(0, full.height, pix.px)
            s.add(pix, phone)
        }
        val down = Math.toDegrees(angle.toDouble())
        val done = down < -47 || (feet >= 3 && down < -36) || since > 25
        runOnUiThread {
            if (strip !== s || isDestroyed) return@runOnUiThread
            if (done) return@runOnUiThread endTilt()
            val text = if (fast) "Slower, slower…" else if (since > 9) "A little further down" else TILT
            status.text = text
            if (since > 4) voice.status(text, 4000)
        }
    }

    /** Emulators do not tilt: from the face to the feet in five seconds. */
    private fun pretended(since: Float): FloatArray {
        val a = Math.toRadians(5.0 - 11 * since)
        val c = kotlin.math.cos(a).toFloat()
        val s = kotlin.math.sin(a).toFloat()
        // Looking north and down by a.
        return floatArrayOf(1f, 0f, 0f, 0f, -s, -c, 0f, c, -s)
    }

    private fun endTilt() {
        val s = strip ?: return
        strip = null
        taking = true
        shutter.recording = false
        shutter.isEnabled = false
        status.text = "Putting you together…"
        voice.tell("Got it! Putting you together.")
        io.execute {
            val from = SystemClock.elapsedRealtime()
            val figure = try {
                s.finish()?.let { Cutter.figure(it, s.arc) }
            } catch (e: Throwable) {
                Log.e("LumaCam", "body", e)
                null
            }
            Log.i("LumaCam", "body: ${s.frames} frames, ${Math.toDegrees(s.highest.toDouble()).toInt()} to ${Math.toDegrees(s.lowest.toDouble()).toInt()} degrees, " +
                "${figure?.px?.w} x ${figure?.px?.h}, tail ${figure?.tail}, ${SystemClock.elapsedRealtime() - from} ms")
            val little = s.highest - s.lowest < 0.3f
            runOnUiThread { deliver(figure, if (little) "Too little was seen. Tilt further down next time." else NOBODY) }
        }
    }

    private fun calm() {
        strip = null
        big.removeCallbacks(next)
        big.text = ""
        count = 0
        armedAt = 0L
        fineSince = 0L
        shutter.recording = false
    }

    /** How the camera is held now, for a selfie from one hand; null when the phone cannot tell. */
    private fun seenNow(): Seen? {
        if (prefs.meWay != 2) return null
        val r = if (Ai.pretend) pretended(5.5f) else {
            val q = attitude.at(SystemClock.elapsedRealtimeNanos() - 40_000_000L) ?: return null
            Quat.matrix(q).let { if (selfie) BodyStrip.front(it) else it }
        }
        return Seen(r, reach * 0.75f, reach)
    }

    /** Tangent of half the long side of the view. */
    private val reach: Float by lazy {
        val cam = try {
            provider?.getCameraInfo(if (selfie) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA)
                ?.let { androidx.camera.camera2.interop.Camera2CameraInfo.from(it) }
        } catch (e: IllegalArgumentException) {
            null
        }
        val focal = cam?.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val size = cam?.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        (if (focal == null || size == null) 0.69f else maxOf(size.width, size.height) / 2 / focal).coerceIn(0.4f, 1.3f)
    }

    private var seen: Seen? = null

    private fun take() {
        val photo = capture ?: return
        seen = seenNow()
        // The way it was held only fits an upright photo.
        if (seen != null) photo.targetRotation = Surface.ROTATION_0
        taking = true
        shutter.isEnabled = false
        val file = File(cacheDir, "me.jpg")
        photo.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                    voice.tell("Got it!")
                    status.text = "Got it!"
                    if (first || seen != null) return cutOut(Uri.fromFile(file))
                    setResult(RESULT_OK, Intent().putExtra("photo", Uri.fromFile(file).toString()).putExtra("stick", prefs.meWay == 1))
                    // The voice would be cut off in the middle of it.
                    big.postDelayed({ finish() }, if (prefs.voice > 0) 700 else 0)
                }

                override fun onError(e: ImageCaptureException) {
                    Log.e("LumaCam", "me", e)
                    taking = false
                    shutter.isEnabled = true
                    toast("Photo failed: ${e.message}")
                    showWay()
                }
            },
        )
    }

    private fun cutOut(photo: Uri) {
        status.text = "Cutting you out…"
        val stick = prefs.meWay == 1
        val held = seen
        io.execute {
            val figure = try {
                Cutter.figure(applicationContext, photo, me = true, stick = stick, longest = 1500, seen = held)
            } catch (e: Throwable) {
                Log.e("LumaCam", "me", e)
                null
            }
            File(cacheDir, "me.jpg").delete()
            runOnUiThread { deliver(figure, NOBODY) }
        }
    }

    private fun deliver(figure: Figure?, problem: String) {
        if (isDestroyed) return
        if (figure == null) {
            taking = false
            shutter.isEnabled = true
            showWay()
            status.text = problem
            voice.tell(problem)
            return
        }
        Figure.latest = figure
        setResult(RESULT_OK, Intent().putExtra("figure", true))
        finish()
    }

    /** Sticks with a button send one of these keys. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode in KEYS) {
            if (event.repeatCount == 0) press()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStart() {
        super.onStart()
        if (::turned.isInitialized) {
            turned.enable()
            attitude.start()
        }
    }

    override fun onStop() {
        super.onStop()
        if (::turned.isInitialized) {
            turned.disable()
            attitude.stop()
            calm()
        }
        voice.hush()
    }

    override fun onDestroy() {
        super.onDestroy()
        voice.close()
        provider?.unbind(*bound)
        finder.close()
        io.shutdown()
    }

    private fun toast(s: String) = Toast.makeText(applicationContext, s, Toast.LENGTH_LONG).show()

    companion object {
        private const val TILT = "Now tilt the phone down slowly, to your feet"
        private const val NOBODY = "Nobody found. Try again with more light."
        private const val STEP = 0.1f
        private val LATER = java.util.concurrent.Executor { it.run() }
        private val KEYS = setOf(
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        )
    }
}
