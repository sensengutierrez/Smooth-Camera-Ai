package io.github.sensengutierrez.lumacam

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import java.io.File
import java.util.concurrent.Executors

/** Tries the drawings and AI effects on a photo from the gallery, and keeps the one chosen as a copy. */
class ArtActivity : ComponentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var image: ImageView
    private lateinit var status: TextView
    private lateinit var saveBtn: TextView
    private val buttons = ArrayList<Pair<Art, TextView>>()
    private var source: Uri? = null
    private var clean = false
    private var small: Bitmap? = null
    private var subject: Plane? = null
    private var found = false
    private var chosen = Art.NONE
    private var asked = 0
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column().apply { fitsSystemWindows = true; setBackgroundColor(INK) }
        val top = row().apply { setPadding(dp(8), dp(4), dp(8), dp(4)) }
        top.addView(pill("Back") { finish() }, lp(WRAP, dp(44), margin = dp(3)))
        status = label("Choose a drawing or an AI effect", 13f, MUTED)
        top.addView(status, lp(0, WRAP, 1f).apply { marginStart = dp(10) })
        root.addView(top, lp(MATCH, WRAP))
        image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Photo" }
        root.addView(image, lp(MATCH, 0, 1f))
        for ((title, list) in listOf("Drawings" to Art.values().filter { !it.ai }, "AI effects" to Art.values().filter { it.ai })) {
            root.addView(label(title, 12f, AMBER).apply { setPadding(dp(14), dp(6), 0, dp(2)) })
            val line = row().apply { setPadding(dp(8), 0, dp(8), 0) }
            for (a in list) {
                val b = pill(a.title) { choose(a) }
                buttons += a to b
                line.addView(b, lp(WRAP, dp(44), margin = dp(3)))
            }
            root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(line) }, lp(MATCH, WRAP))
        }
        val bottom = row().apply { setPadding(dp(8), dp(10), dp(8), dp(14)) }
        val compare = pill("Hold: before") {}
        compare.setOnTouchListener { v, e ->
            if (e.action == android.view.MotionEvent.ACTION_DOWN) small?.let(image::setImageBitmap)
            if (e.action == android.view.MotionEvent.ACTION_UP || e.action == android.view.MotionEvent.ACTION_CANCEL) {
                choose(chosen, again = false)
                v.performClick()
            }
            true
        }
        saveBtn = pill("Save copy") { save() }.apply { highlight(true) }
        bottom.addView(compare, lp(0, dp(48), 1f, dp(3)))
        bottom.addView(saveBtn, lp(0, dp(48), 1f, dp(3)))
        root.addView(bottom, lp(MATCH, WRAP))
        setContentView(root)
        mark()
        // The untouched twin has no watermark yet, which would otherwise be drawn too.
        val twin = intent.getStringExtra("twin")
        clean = twin != null
        val uri = Uri.parse(twin ?: intent.getStringExtra("uri") ?: return finish())
        source = uri
        io.execute {
            val b = try {
                Cutter.open(applicationContext, uri, 1100)
            } catch (e: Throwable) {
                null
            }
            runOnUiThread {
                if (b == null) {
                    toast("Could not open the photo")
                    return@runOnUiThread finish()
                }
                small = b
                image.setImageBitmap(b)
            }
        }
    }

    private fun mark() {
        for ((a, b) in buttons) b.highlight(a == chosen)
        saveBtn.isEnabled = chosen != Art.NONE && !saving
        saveBtn.alpha = if (saveBtn.isEnabled) 1f else 0.45f
    }

    private fun choose(a: Art, again: Boolean = true) {
        val base = small ?: return
        chosen = a
        mark()
        val ticket = ++asked
        if (a == Art.NONE) return image.setImageBitmap(base)
        if (again) status.text = if (a.ai && !found) "Finding the subject…" else "Drawing…"
        io.execute {
            // Later choices make earlier ones pointless.
            if (ticket != asked) return@execute
            if (a.ai && !found) {
                subject = try { Ai.subject(base) } catch (e: Throwable) { null }
                found = true
            }
            val out = try { Painter.paint(base, a, subject) } catch (e: Throwable) { null }
            runOnUiThread {
                if (ticket != asked || isDestroyed) return@runOnUiThread
                if (out != null) image.setImageBitmap(out)
                status.text = when {
                    out == null -> "This effect failed"
                    a.ai && subject == null -> "${a.title}: no clear subject found"
                    else -> "${a.title} · ${a.hint}"
                }
            }
        }
    }

    private fun save() {
        val uri = source ?: return
        if (saving || chosen == Art.NONE) return
        saving = true
        saveBtn.text = "Saving…"
        mark()
        val art = chosen
        val prefs = Prefs(this)
        io.execute {
            val file = File(cacheDir, "art_out.jpg")
            val done = try {
                val full = Cutter.open(applicationContext, uri, Painter.LONGEST)
                val drawn = Painter.paint(full, art, subject)
                full.recycle()
                if (clean) PhotoSaver.finish(drawn, Stamp.of(prefs))
                PhotoSaver.write(drawn, file)
                drawn.recycle()
                PhotoSaver.publish(applicationContext, file, "IMG_${PhotoSaver.stamp()}_art")
            } catch (e: Throwable) {
                runOnUiThread { toast("Could not save: ${e.message}") }
                null
            }
            file.delete()
            runOnUiThread {
                saving = false
                saveBtn.text = "Save copy"
                mark()
                if (done != null) {
                    setResult(RESULT_OK, Intent().putExtra("uri", done.toString()))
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
