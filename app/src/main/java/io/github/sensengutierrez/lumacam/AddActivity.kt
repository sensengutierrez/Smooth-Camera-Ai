package io.github.sensengutierrez.lumacam

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Puts a person (or anything else) from one photo into another, for instance oneself onto a small planet. The AI cuts
 * them out; fingers move, size and turn them.
 */
class AddActivity : ComponentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var saveBtn: TextView
    private lateinit var board: Board
    private var target: Uri? = null
    private var saving = false

    private val pick = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) cutOut(uri, me = false) else if (board.sticker == null) finish()
    }

    private val camera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val photo = r.data?.getStringExtra("photo")
        when {
            photo != null -> cutOut(Uri.parse(photo), me = true, stick = r.data?.getBooleanExtra("stick", false) == true)
            r.data?.getBooleanExtra("gallery", false) == true -> pick.launch("image/*")
            board.sticker == null -> finish()
        }
    }

    private fun openCamera() = camera.launch(
        Intent(this, MeActivity::class.java).putExtra("uri", target.toString()).putExtra("name", intent.getStringExtra("name")),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = Uri.parse(intent.getStringExtra("uri") ?: return finish())
        target = uri
        val root = column().apply { fitsSystemWindows = true; setBackgroundColor(INK) }
        val top = row().apply { setPadding(dp(8), dp(4), dp(16), dp(4)) }
        top.addView(pill("Back") { finish() }, lp(WRAP, dp(44), margin = dp(3)))
        status = label("Add yourself", 13f, MUTED)
        top.addView(status, lp(0, WRAP, 1f).apply { marginStart = dp(12) })
        root.addView(top, lp(MATCH, WRAP))
        board = Board(this)
        root.addView(board, lp(MATCH, 0, 1f))
        val bottom = row().apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(6), dp(8), dp(12)) }
        saveBtn = pill("Save") { save() }.apply { highlight(true) }
        for (v in listOf(pill("Camera") { openCamera() }, pill("Gallery") { pick.launch("image/*") }, pill("Flip") { board.flip() }, saveBtn)) {
            bottom.addView(v, lp(0, dp(48), 1f, dp(3)))
        }
        root.addView(bottom, lp(MATCH, WRAP))
        setContentView(root)
        io.execute {
            val bmp = try {
                open(uri, 2700)
            } catch (e: Throwable) {
                null
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (bmp == null) {
                    toast("Cannot open this photo")
                    finish()
                    return@runOnUiThread
                }
                board.setBase(bmp, intent.getStringExtra("name") ?: "")
                val test = intent.getStringExtra("add")
                if (savedInstanceState == null) if (BuildConfig.DEBUG && test != null) cutOut(Uri.parse(test), me = false) else openCamera()
            }
        }
    }

    private fun open(uri: Uri, longest: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, i, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired = true
            val k = longest.toFloat() / maxOf(i.size.width, i.size.height)
            if (k < 1) d.setTargetSize((i.size.width * k).toInt(), (i.size.height * k).toInt())
        }

    private fun cutOut(uri: Uri, me: Boolean, stick: Boolean = false) {
        status.text = "Cutting out…"
        io.execute {
            var cropped = false
            val cut = try {
                val photo = open(uri, 2000)
                val mask = if (me) Ai.whole(photo, stick) else Ai.subject(photo)
                cropped = mask?.let { Stand.of(it) }?.cropped == true
                val pix = ArrayPix(photo.width, photo.height)
                BitmapPix(photo).read(0, photo.height, pix.px)
                photo.recycle()
                mask?.let { Studio.sticker(pix, it) }?.let { Bitmap.createBitmap(it.px, it.w, it.h, Bitmap.Config.ARGB_8888) }
            } catch (e: Throwable) {
                android.util.Log.w("LumaCam", "add", e)
                null
            }
            if (uri.scheme == "file" && me) uri.path?.let { File(it).delete() }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (cut == null) {
                    status.text = "Nobody found. Try again with more light."
                    return@runOnUiThread
                }
                board.put(cut, cropped)
                status.text = "One finger moves, two fingers size and turn"
            }
        }
    }

    private fun save() {
        if (saving || board.sticker == null) return
        saving = true
        saveBtn.text = "Saving…"
        val out = board.render() ?: return
        io.execute {
            val file = File(cacheDir, "added.jpg")
            val uri = try {
                PhotoSaver.write(out, file)
                PhotoSaver.publish(applicationContext, file, "IMG_${PhotoSaver.stamp()}_me")
            } catch (e: Throwable) {
                null
            }
            out.recycle()
            file.delete()
            runOnUiThread {
                saving = false
                saveBtn.text = "Save"
                if (uri == null) toast("Could not save") else {
                    setResult(RESULT_OK, Intent().putExtra("uri", uri.toString()))
                    toast("Saved as a new photo")
                    finish()
                }
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    /** The picture with the cut-out on it. The cut-out's place is kept in pixels of the picture. */
    class Board(context: Context) : View(context) {
        var sticker: Bitmap? = null
            private set
        private var base: Bitmap? = null
        private var name = ""
        private var shadow: Bitmap? = null
        private val shadowAt = IntArray(2)
        private var x = 0f
        private var y = 0f
        private var size = 1f
        private var turn = 0f
        private var mirror = false
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val dark = Paint(Paint.FILTER_BITMAP_FLAG).apply { color = 0xFF000000.toInt(); alpha = 90 }

        init {
            contentDescription = "Place the cut-out"
        }

        fun setBase(b: Bitmap, title: String) {
            base = b
            name = title
            invalidate()
        }

        /** A quick look while the camera runs; null takes the person away. */
        fun live(cut: Bitmap?, cropped: Boolean) {
            val old = sticker
            sticker = cut.takeIf { base != null }
            if (sticker != null) seat(cropped)
            invalidate()
            old?.recycle()
        }

        fun put(cut: Bitmap, cropped: Boolean) {
            if (base == null) return
            sticker = cut
            shadow = cut.extractAlpha(Paint().apply { maskFilter = BlurMaskFilter(cut.height / 28f, BlurMaskFilter.Blur.NORMAL) }, shadowAt)
            mirror = false
            seat(cropped)
            invalidate()
        }

        private fun seat(cropped: Boolean) {
            val b = base ?: return
            val cut = sticker ?: return
            turn = 0f
            x = b.width / 2f
            if (cropped) {
                // Half a person would float; they look up from the lower edge, as if they held the camera.
                size = minOf(b.height * 0.5f / cut.height, b.width * 0.8f / cut.width)
                y = b.height - cut.height * size / 2 + 1
                return
            }
            size = b.height * (if (name.contains("_planet")) 0.27f else 0.34f) / cut.height
            // On a planet they stand on top of it; elsewhere near the lower edge.
            y = if (name.contains("_planet")) b.height / 2f - b.width * 0.22f - cut.height * size / 2 else b.height * 0.94f - cut.height * size / 2
        }

        fun flip() {
            mirror = !mirror
            invalidate()
        }

        private fun place(): Matrix = Matrix().apply {
            val s = sticker!!
            postTranslate(-s.width / 2f, -s.height / 2f)
            postScale(if (mirror) -size else size, size)
            postRotate(turn)
            postTranslate(x, y)
        }

        private fun paintOn(c: Canvas) {
            val s = sticker ?: return
            val m = place()
            shadow?.let {
                val under = Matrix().apply { setTranslate(shadowAt[0].toFloat(), shadowAt[1].toFloat()) }
                under.postConcat(m)
                under.postTranslate(s.height * size * 0.012f, s.height * size * 0.02f)
                c.drawBitmap(it, under, dark)
            }
            c.drawBitmap(s, m, paint)
        }

        fun render(): Bitmap? {
            val b = base ?: return null
            return b.copy(Bitmap.Config.ARGB_8888, true).also { paintOn(Canvas(it)) }
        }

        private fun scale() = base?.let { minOf(width / it.width.toFloat(), height / it.height.toFloat()) } ?: 1f

        override fun onDraw(canvas: Canvas) {
            val b = base ?: return
            val k = scale()
            canvas.translate((width - b.width * k) / 2, (height - b.height * k) / 2)
            canvas.scale(k, k)
            canvas.clipRect(0, 0, b.width, b.height)
            canvas.drawBitmap(b, 0f, 0f, paint)
            paintOn(canvas)
        }

        private var lastX = 0f
        private var lastY = 0f
        private var lastGap = 0f
        private var lastAngle = 0f
        private var fingers = 0

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (sticker == null) return true
            val up = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
            val on = (0 until e.pointerCount).filter { it != up }.take(2)
            val mx = on.map { e.getX(it) }.average().toFloat()
            val my = on.map { e.getY(it) }.average().toFloat()
            val gap = if (on.size < 2) 0f else hypot(e.getX(on[1]) - e.getX(on[0]), e.getY(on[1]) - e.getY(on[0]))
            val angle = if (on.size < 2) 0f else Math.toDegrees(atan2(e.getY(on[1]) - e.getY(on[0]), e.getX(on[1]) - e.getX(on[0])).toDouble()).toFloat()
            if (e.actionMasked == MotionEvent.ACTION_MOVE && on.size == fingers) {
                val k = scale()
                x += (mx - lastX) / k
                y += (my - lastY) / k
                if (on.size == 2 && lastGap > 20) {
                    size = (size * gap / lastGap).coerceIn(0.03f, 8f)
                    turn += angle - lastAngle
                }
                invalidate()
            }
            fingers = on.size
            lastX = mx
            lastY = my
            lastGap = gap
            lastAngle = angle
            return true
        }
    }
}
