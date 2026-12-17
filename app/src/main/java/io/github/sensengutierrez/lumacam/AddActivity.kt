package io.github.sensengutierrez.lumacam

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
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
            r.data?.getBooleanExtra("figure", false) == true -> Figure.latest?.let {
                Figure.latest = null
                board.put(Cutter.Sticker(it))
                placeHint()
            }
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
                Cutter.open(applicationContext, uri, 2700)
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

    private fun name() = intent.getStringExtra("name") ?: ""

    private fun placeHint() {
        status.text = if (Cutter.tunnel(name()) != null) "Drag around the world, pinch for size" else "One finger moves, two fingers size and turn"
    }

    private fun cutOut(uri: Uri, me: Boolean, stick: Boolean = false) {
        status.text = "Cutting out…"
        io.execute {
            val cut = try {
                Cutter.figure(applicationContext, uri, me, stick, if (Cutter.tunnel(name()) != null) 1500 else 2000)?.let { Cutter.Sticker(it) }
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
                board.put(cut)
                placeHint()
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

    /**
     * The picture with the person in it. In a planet or a tunnel they are bent with the world and moved around it; in other
     * pictures their place is kept in pixels of the picture.
     */
    class Board(context: Context) : View(context) {
        var sticker: Cutter.Sticker? = null
            private set
        private var base: Bitmap? = null
        private var mean = FloatArray(3)
        private var globe: Globe? = null
        private var pose = Pose(0f, 0f, 1f)
        private var x = 0f
        private var y = 0f
        private var size = 1f
        private var turn = 0f
        private var mirror = false
        private var quick = false
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

        init {
            contentDescription = "Place the cut-out"
        }

        fun setBase(b: Bitmap, title: String) {
            base = b
            mean = Cutter.mean(b)
            globe = Cutter.tunnel(title)?.let { Globe(b.width, b.height, it) }
            invalidate()
        }

        /** A quick look while the camera runs; null takes the person away. */
        fun live(next: Cutter.Sticker?) {
            quick = true
            show(next)
        }

        fun put(next: Cutter.Sticker) {
            quick = false
            mirror = false
            show(next)
        }

        private fun show(next: Cutter.Sticker?) {
            val old = sticker
            sticker = next.takeIf { base != null }
            sticker?.let {
                it.suit(mean)
                seat(it.figure)
            }
            invalidate()
            old?.recycle()
        }

        private fun seat(f: Figure) {
            val b = base ?: return
            val on = globe
            if (on != null) {
                pose = f.pose(on.tunnel)
                return
            }
            turn = 0f
            x = b.width / 2f
            if (f.cropped) {
                // Half a person would float; they look up from the lower edge, as if they held the camera.
                size = minOf(b.height * 0.5f / f.px.h, b.width * 0.8f / f.px.w)
                y = b.height - f.px.h * size / 2 + 1
                return
            }
            size = b.height * 0.34f / f.px.h
            y = b.height * 0.94f - f.px.h * size / 2
        }

        fun flip() {
            mirror = !mirror
            invalidate()
        }

        private fun place(): Matrix = Matrix().apply {
            val s = sticker!!.bmp
            postTranslate(-s.width / 2f, -s.height / 2f)
            postScale(if (mirror) -size else size, size)
            postRotate(turn)
            postTranslate(x, y)
        }

        private fun paintOn(c: Canvas) {
            val s = sticker ?: return
            val on = globe ?: return s.paintFlat(c, place(), size)
            c.save()
            if (mirror) {
                // About the line from the centre through the person.
                val a = Math.toDegrees(pose.az.toDouble()).toFloat() * if (on.tunnel) -1 else 1
                c.rotate(a, on.w / 2f, on.h / 2f)
                c.scale(-1f, 1f, on.w / 2f, on.h / 2f)
                c.rotate(-a, on.w / 2f, on.h / 2f)
            }
            s.paintInto(c, on, pose, shade = !quick)
            c.restore()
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
            val b = base ?: return true
            if (sticker == null) return true
            val up = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
            val on = (0 until e.pointerCount).filter { it != up }.take(2)
            if (on.isEmpty()) return true
            val k = scale()
            val mx = (on.map { e.getX(it) }.average().toFloat() - (width - b.width * k) / 2) / k
            val my = (on.map { e.getY(it) }.average().toFloat() - (height - b.height * k) / 2) / k
            val gap = if (on.size < 2) 0f else hypot(e.getX(on[1]) - e.getX(on[0]), e.getY(on[1]) - e.getY(on[0]))
            val angle = if (on.size < 2) 0f else Math.toDegrees(atan2(e.getY(on[1]) - e.getY(on[0]), e.getX(on[1]) - e.getX(on[0])).toDouble()).toFloat()
            if (e.actionMasked == MotionEvent.ACTION_MOVE && on.size == fingers) {
                val ball = globe
                val two = on.size == 2 && lastGap > 20
                var more = angle - lastAngle
                if (more > 180) more -= 360
                if (more < -180) more += 360
                if (ball == null) {
                    x += mx - lastX
                    y += my - lastY
                    if (two) {
                        size = (size * gap / lastGap).coerceIn(0.03f, 8f)
                        turn += more
                    }
                } else {
                    // Close to the centre a small step would turn the whole world.
                    if (ball.fromCentre(mx, my) > 0.1f && ball.fromCentre(lastX, lastY) > 0.1f) {
                        val from = ball.direction(lastX, lastY)
                        val to = ball.direction(mx, my)
                        pose.az += to[0] - from[0]
                        pose.top = (pose.top + to[1] - from[1]).coerceIn(-0.9f, 1.45f)
                    }
                    if (two) {
                        pose.size = (pose.size * gap / lastGap).coerceIn(0.2f, 4f)
                        pose.lean = (pose.lean + Math.toRadians(more.toDouble()).toFloat() * if (mirror) -1 else 1).coerceIn(-1.2f, 1.2f)
                    }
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
