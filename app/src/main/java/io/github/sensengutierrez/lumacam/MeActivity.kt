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
 * and shoots by itself when all of them is in the picture.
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
    private lateinit var stickBtn: TextView
    private lateinit var freeBtn: TextView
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
        stickBtn = pill("With stick") { setStick(true) }
        freeBtn = pill("Without stick") { setStick(false) }
        for (b in listOf(stickBtn, freeBtn)) ways.addView(b, lp(0, dp(44), 1f, dp(3)))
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

    private fun intro() = if (prefs.stick) "Hold the stick out and press the button." else "Put the phone down, press the button, then step back."

    private fun setStick(on: Boolean) {
        prefs.stick = on
        calm()
        showWay()
        voice.tell(intro())
    }

    private fun showWay() {
        stickBtn.highlight(prefs.stick)
        freeBtn.highlight(!prefs.stick)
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
            .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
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
            bmp = image.toBitmap()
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
                Cutter.Sticker(Figure.of(ArrayPix(cw, ch, px), x0, y0, w, h, FloatArray(3)))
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
                follow(stand)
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
        if (count > 0 || armedAt > 0) {
            calm()
            showWay()
            return
        }
        if (prefs.stick) {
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

    private fun calm() {
        big.removeCallbacks(next)
        big.text = ""
        count = 0
        armedAt = 0L
        fineSince = 0L
        shutter.recording = false
    }

    private fun take() {
        val photo = capture ?: return
        taking = true
        shutter.isEnabled = false
        val file = File(cacheDir, "me.jpg")
        photo.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                    voice.tell("Got it!")
                    status.text = "Got it!"
                    if (first) return cutOut(Uri.fromFile(file))
                    setResult(RESULT_OK, Intent().putExtra("photo", Uri.fromFile(file).toString()).putExtra("stick", prefs.stick))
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
        val stick = prefs.stick
        io.execute {
            val figure = try {
                Cutter.figure(applicationContext, photo, me = true, stick = stick, longest = 1500)
            } catch (e: Throwable) {
                Log.e("LumaCam", "me", e)
                null
            }
            File(cacheDir, "me.jpg").delete()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (figure == null) {
                    taking = false
                    shutter.isEnabled = true
                    showWay()
                    status.text = "Nobody found. Try again with more light."
                    voice.tell("Nobody found. Try again with more light.")
                    return@runOnUiThread
                }
                Figure.latest = figure
                setResult(RESULT_OK, Intent().putExtra("figure", true))
                finish()
            }
        }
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
        if (::turned.isInitialized) turned.enable()
    }

    override fun onStop() {
        super.onStop()
        if (::turned.isInitialized) {
            turned.disable()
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
        private val LATER = java.util.concurrent.Executor { it.run() }
        private val KEYS = setOf(
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        )
    }
}
