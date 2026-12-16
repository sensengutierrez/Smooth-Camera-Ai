package io.github.sensengutierrez.lumacam

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.pow

/** "ƒ1.4" for the strongest blur down to "ƒ16" for almost none. */
fun apertureText(strength: Int) = String.format(java.util.Locale.US, "ƒ%.1f", 16 * (1.4 / 16).pow(strength / 100.0))

/** Chooses focus and depth after the photo was taken. Works on any photo; the result is saved as a copy. */
class FocusActivity : ComponentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var image: ImageView
    private lateinit var status: TextView
    private lateinit var saveBtn: TextView
    private lateinit var spotRow: View
    private lateinit var source: File
    private var clean = false
    private var base: ArrayPix? = null
    private var subject: Plane? = null
    private var before: Bitmap? = null
    private var after: Bitmap? = null
    private var x = 0.5f
    private var y = 0.5f
    private var onSubject = true
    private var depth = 60
    private var size = 35
    private var asked = 0
    private var saving = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = File(cacheDir, "focus_in.jpg")
        val root = column().apply { fitsSystemWindows = true; setBackgroundColor(INK) }
        val top = row().apply { setPadding(dp(8), dp(4), dp(16), dp(4)) }
        top.addView(pill("Back") { finish() }, lp(WRAP, dp(44), margin = dp(3)))
        status = label("Finding the subject…", 13f, MUTED)
        top.addView(status, lp(0, WRAP, 1f).apply { marginStart = dp(12) })
        root.addView(top, lp(MATCH, WRAP))
        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Tap what should be sharp"
            setOnTouchListener { v, e ->
                if (e.action == MotionEvent.ACTION_UP) {
                    pick(e.x, e.y)
                    v.performClick()
                }
                true
            }
        }
        val stage = FrameLayout(this)
        stage.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(stage, lp(MATCH, 0, 1f))
        val box = column().apply { setPadding(dp(14), dp(6), dp(14), dp(4)) }
        box.addView(sliderRow("Depth", 100, depth, ::apertureText) { depth = it; redraw() })
        spotRow = sliderRow("Spot size", 100, size, { "$it%" }) { size = it; redraw() }.apply { visibility = View.GONE }
        box.addView(spotRow)
        root.addView(box, lp(MATCH, WRAP))
        val bottom = row().apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(6), dp(8), dp(12)) }
        val compare = pill("Hold: before") {}
        compare.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_DOWN) image.setImageBitmap(before)
            if (e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) {
                image.setImageBitmap(after ?: before)
                v.performClick()
            }
            true
        }
        saveBtn = pill("Save copy") { save() }.apply { highlight(true) }
        bottom.addView(compare, lp(0, dp(48), 1f, dp(3)))
        bottom.addView(saveBtn, lp(0, dp(48), 1f, dp(3)))
        root.addView(bottom, lp(MATCH, WRAP))
        setContentView(root)
        // The untouched twin is the better start: the photo itself may already be blurred.
        val twin = intent.getStringExtra("twin")
        clean = twin != null
        val uri = Uri.parse(twin ?: intent.getStringExtra("uri") ?: return finish())
        io.execute { load(uri) }
    }

    private fun load(uri: Uri) {
        try {
            (contentResolver.openInputStream(uri) ?: throw IOException("Cannot open photo")).use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val full = PhotoSaver.upright(PhotoSaver.decode(source), ExifInterface(source))
            val pix = Bands.shrink(BitmapPix(full), 1100)
            val small = Bitmap.createScaledBitmap(full, maxOf(1, full.width * 768 / maxOf(full.width, full.height)),
                maxOf(1, full.height * 768 / maxOf(full.width, full.height)), true)
            base = pix
            subject = Ai.subject(small)
            if (small !== full) full.recycle()
            val shown = Bitmap.createBitmap(pix.px, pix.w, pix.h, Bitmap.Config.ARGB_8888)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                before = shown
                onSubject = subject != null
                image.setImageBitmap(shown)
                hint()
                redraw()
            }
        } catch (e: Throwable) {
            runOnUiThread {
                toast("Cannot open this photo: ${e.message}")
                finish()
            }
        }
    }

    private fun hint() {
        status.text = if (subject == null) "Tap what should be sharp"
        else if (onSubject) "Subject in focus. Tap the background to switch."
        else "Background in focus. Tap the subject to switch."
        spotRow.visibility = if (subject == null) View.VISIBLE else View.GONE
    }

    private fun pick(px: Float, py: Float) {
        val b = before ?: return
        val k = minOf(image.width / b.width.toFloat(), image.height / b.height.toFloat())
        val u = (px - (image.width - b.width * k) / 2) / (b.width * k)
        val v = (py - (image.height - b.height * k) / 2) / (b.height * k)
        if (u !in 0f..1f || v !in 0f..1f) return
        x = u
        y = v
        subject?.let { onSubject = it.at((u * 999).toInt(), (v * 999).toInt(), 1000, 1000) > 0.5f }
        hint()
        redraw()
    }

    private fun blur(img: Pix) {
        val mask = subject
        val s = depth / 100f
        if (mask == null) Portrait.blurOutside(img, x, y, size / 100f, s)
        else Portrait.blurAround(img, if (onSubject) mask else Plane(mask.w, mask.h, FloatArray(mask.v.size) { 1 - mask.v[it] }), s)
    }

    private fun redraw() {
        val from = base ?: return
        val mine = ++asked
        io.execute {
            // Sliders ask faster than this can draw; only the latest wish counts.
            if (mine != asked) return@execute
            val copy = ArrayPix(from.w, from.h, from.px.clone())
            blur(copy)
            val bmp = Bitmap.createBitmap(copy.px, copy.w, copy.h, Bitmap.Config.ARGB_8888)
            runOnUiThread {
                if (isDestroyed || mine != asked) return@runOnUiThread
                after = bmp
                image.setImageBitmap(bmp)
            }
        }
    }

    private fun save() {
        if (saving || base == null) return
        saving = true
        saveBtn.text = "Saving…"
        val prefs = Prefs(this)
        io.execute {
            val file = File(cacheDir, "focus_out.jpg")
            val uri = try {
                var full = PhotoSaver.upright(PhotoSaver.decode(source), ExifInterface(source))
                blur(BitmapPix(full))
                // The twin is the plain picture, so it still needs the finish that is switched on.
                if (clean && prefs.phoneStyle) full = PhotoSaver.develop(full, Recipe(phoneStyle = prefs.clarity / 100f)).first
                PhotoSaver.write(full, file)
                full.recycle()
                PhotoSaver.publish(applicationContext, file, "IMG_${PhotoSaver.stamp()}_focus")
            } catch (e: Throwable) {
                runOnUiThread { toast("Could not save: ${e.message}") }
                null
            }
            runOnUiThread {
                saving = false
                saveBtn.text = "Save copy"
                if (uri != null) {
                    setResult(RESULT_OK, Intent().putExtra("uri", uri.toString()))
                    toast("Saved as a copy")
                    finish()
                }
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }
}
