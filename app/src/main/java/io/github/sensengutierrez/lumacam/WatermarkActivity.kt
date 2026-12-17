package io.github.sensengutierrez.lumacam

import android.graphics.Bitmap
import android.os.Bundle
import android.text.InputFilter
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.widget.doAfterTextChanged
import java.util.concurrent.Executors

/** Name, letters, colours and light of the visible watermark, tried out on the last photo. Everything is kept at once. */
class WatermarkActivity : ComponentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private lateinit var image: ImageView
    private var base: Bitmap? = null
    private val marks = ArrayList<() -> Unit>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val root = column().apply { fitsSystemWindows = true; setBackgroundColor(INK) }
        val top = row().apply { setPadding(dp(8), dp(4), dp(16), dp(4)) }
        top.addView(pill("Done") { finish() }.apply { highlight(true) }, lp(WRAP, dp(44), margin = dp(3)))
        top.addView(label("Watermark", 18f), lp(0, WRAP, 1f).apply { marginStart = dp(12) })
        root.addView(top, lp(MATCH, WRAP))
        image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Preview" }
        root.addView(image, lp(MATCH, 0, 1f))
        val list = column().apply { setPadding(0, dp(6), 0, dp(16)) }
        root.addView(ScrollView(this).apply { addView(list) }, lp(MATCH, 0, 1.15f))

        val input = EditText(this).apply {
            setText(prefs.author)
            hint = "Your name or shop"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            filters = arrayOf(InputFilter.LengthFilter(40))
            setTextColor(PAPER)
            setHintTextColor(MUTED)
            doAfterTextChanged {
                prefs.author = it.toString()
                // Someone who types a name wants to see it.
                if (prefs.watermark and 1 == 0) prefs.watermark = prefs.watermark or 1
                show()
            }
        }
        list.addView(input, LinearLayout.LayoutParams(MATCH, dp(52)).apply { setMargins(dp(14), 0, dp(14), 0) })

        strip(list, "Show", listOf("Name", "Date and time", "LumaCam sign"), { i ->
            when (i) { 0 -> prefs.watermark and 1 != 0; 1 -> prefs.watermark and 2 != 0; else -> prefs.markLook.brand }
        }) { i -> if (i < 2) prefs.watermark = prefs.watermark xor (i + 1) else change { it.copy(brand = !it.brand) } }
        strip(list, "Design", Stamp.STYLES, { it == prefs.markLook.style }) { i ->
            on()
            change { it.copy(style = i) }
        }
        strip(list, "Letters", Stamp.FONTS.map { it.name }, { it == prefs.markLook.font }, { v, i -> v.typeface = Stamp.face(i); v.textSize = 15f }) { i ->
            on()
            change { it.copy(font = i) }
        }
        strip(list, "Colour", Stamp.TINTS.map { "●  " + it.first }, { it == prefs.markLook.tint }) { i -> change { it.copy(tint = i) } }
        strip(list, "Place", Stamp.PLACES, { it == prefs.markLook.place }) { i -> change { it.copy(place = i) } }
        strip(list, "Size", Stamp.SIZES, { it == prefs.markLook.size }) { i -> change { it.copy(size = i) } }
        setContentView(root)
        show()
        io.execute {
            val b = try {
                val last = MediaRepo.list(this).firstOrNull { !it.video && "_panorama" !in it.name }
                // Without its lower end, where an older watermark would show through the new one.
                last?.let { Cutter.open(applicationContext, it.uri, 1400) }?.let { Bitmap.createBitmap(it, 0, 0, it.width, it.height * 85 / 100) }
            } catch (e: Throwable) {
                null
            } ?: SampleScene.draw(900).let { Bitmap.createBitmap(it.px, it.w, it.h, Bitmap.Config.ARGB_8888) }
            runOnUiThread {
                base = b
                show()
            }
        }
    }

    /** A design chosen while everything is hidden would look like a broken button. */
    private fun on() {
        if (prefs.watermark == 0) prefs.watermark = 1
    }

    private fun change(f: (Stamp.Look) -> Stamp.Look) {
        prefs.markLook = f(prefs.markLook)
    }

    private fun strip(
        list: LinearLayout, title: String, names: List<String>, chosen: (Int) -> Boolean,
        dress: (TextView, Int) -> Unit = { _, _ -> }, pick: (Int) -> Unit,
    ) {
        list.addView(label(title, 12f, AMBER).apply { setPadding(dp(18), dp(8), 0, dp(2)) })
        val line = row().apply { setPadding(dp(12), 0, dp(12), 0) }
        val all = names.mapIndexed { i, n ->
            pill(n) {
                pick(i)
                show()
            }.also {
                dress(it, i)
                line.addView(it, lp(WRAP, dp(44), margin = dp(3)))
            }
        }
        marks += { all.forEachIndexed { i, v -> v.highlight(chosen(i)) } }
        list.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(line) }, lp(MATCH, WRAP))
    }

    private fun show() {
        marks.forEach { it() }
        val b = base ?: return
        image.setImageBitmap(b.copy(Bitmap.Config.ARGB_8888, true).also { Stamp.of(prefs).draw(it) })
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }
}
