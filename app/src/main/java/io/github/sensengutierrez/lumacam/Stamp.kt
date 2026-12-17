package io.github.sensengutierrez.lumacam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The visible watermark in the lower left corner, and the author's notes inside the file. */
class Stamp(
    /** Show the app's and the author's name, and the time. */
    val name: Boolean, val time: Boolean,
    val author: String, private val passcode: String, val hidden: Boolean,
    private val taken: Date = Date(),
) {
    val visible get() = name || time

    /** The codes of the hidden mark. */
    val codes get() = if (!hidden) emptyList() else if (passcode.isEmpty()) listOf(Mark.APP) else listOf(Mark.APP, mine(passcode))

    fun draw(b: Bitmap) {
        if (!visible) return
        val c = Canvas(b)
        val size = minOf(b.width, b.height) * 0.03f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF2FFFFFF.toInt()
            setShadowLayer(size * 0.25f, 0f, size * 0.05f, 0xA0000000.toInt())
        }
        val left = size * 1.6f
        var y = b.height - size * 1.6f
        if (time) {
            paint.textSize = size * if (name) 0.78f else 1f
            paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            val x = if (name) left + size * 2.3f else left
            text(c, SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.US).format(taken), x, y, paint)
            y -= size * 1.15f
        }
        if (!name) return
        val x = left + size * 2.3f
        paint.textSize = size
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        text(c, if (author.isEmpty()) "LumaCam" else "LumaCam  |  $author", x, y, paint)
        // Our own sign: a lens with a light in it.
        val r = size * 0.85f
        val cy = if (time) y + size * 0.22f else y - size * 0.35f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = size * 0.16f
        c.drawCircle(left + r, cy, r, paint)
        paint.style = Paint.Style.FILL
        paint.color = AMBER
        c.drawCircle(left + r * 1.28f, cy - r * 0.28f, r * 0.3f, paint)
    }

    /** White with a thin dark rim, readable on snow and at night. */
    private fun text(c: Canvas, s: String, x: Float, y: Float, paint: Paint) {
        val rim = Paint(paint).apply {
            style = Paint.Style.STROKE
            strokeWidth = textSize * 0.1f
            color = 0x73000000
        }
        c.drawText(s, x, y, rim)
        c.drawText(s, x, y, paint)
    }

    companion object {
        fun mine(passcode: String) = "own|$passcode"

        fun of(p: Prefs) = Stamp(
            name = p.watermark and 1 != 0, time = p.watermark and 2 != 0,
            author = p.author, passcode = p.passcode, hidden = p.hiddenMark,
        )
    }
}
