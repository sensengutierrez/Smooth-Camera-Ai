package io.github.sensengutierrez.lumacam

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The visible watermark, and the author's notes inside the file. */
class Stamp(
    /** Show the author's name, and the time. */
    val name: Boolean, val time: Boolean,
    val author: String, private val passcode: String, val hidden: Boolean,
    private val look: Look = Look(), private val taken: Date = Date(),
) {
    /** Numbers into the lists below. [brand]: the app's sign and name stand in front. */
    data class Look(
        val style: Int = 0, val font: Int = 0, val tint: Int = 0, val place: Int = 0, val size: Int = 1, val brand: Boolean = true,
    ) {
        override fun toString() = listOf(style, font, tint, place, size, if (brand) 1 else 0).joinToString(",")

        companion object {
            fun parse(s: String?): Look {
                val n = s?.split(",")?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 6 } ?: return Look()
                return Look(
                    n[0].coerceIn(STYLES.indices), n[1].coerceIn(FONTS.indices), n[2].coerceIn(TINTS.indices),
                    n[3].coerceIn(PLACES.indices), n[4].coerceIn(SIZES.indices), n[5] == 1,
                )
            }
        }
    }

    val visible get() = name || time

    /** The codes of the hidden mark. */
    val codes get() = if (!hidden) emptyList() else if (passcode.isEmpty()) listOf(Mark.APP) else listOf(Mark.APP, mine(passcode))

    fun draw(b: Bitmap) {
        if (!visible) return
        val c = Canvas(b)
        val short = minOf(b.width, b.height)
        val size = short * 0.03f * SCALE[look.size]
        val tint = TINTS[look.tint].second
        if (STYLES[look.style] == "Edge glow") edges(c, b.width, b.height, tint)

        val face = face(look.font)
        val words = if (!name) null else if (author.isEmpty()) "LumaCam" else if (look.brand) "LumaCam  |  $author" else author
        val date = if (!time) null else SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.US).format(taken)
        val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size * FONTS[look.font].scale; typeface = face }
        val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size * FONTS[look.font].scale * if (words != null) 0.72f else 1f
            typeface = face
        }
        // Long names get smaller rather than leaving the picture.
        val sign = look.brand && words != null
        val r = size * 0.85f
        val lead = if (sign) size * 2.3f else 0f
        val room = b.width - size * 3.4f - lead
        val wish = maxOf(words?.let(big::measureText) ?: 0f, date?.let(small::measureText) ?: 0f)
        if (wish > room) for (p in listOf(big, small)) p.textSize *= room / wish
        val wide = lead + maxOf(words?.let(big::measureText) ?: 0f, date?.let(small::measureText) ?: 0f)
        val up = if (words != null) -big.fontMetrics.ascent else 0f
        val down = if (words != null) big.fontMetrics.descent else 0f
        val low = if (date != null) small.textSize * 1.12f else 0f
        val tall = up + down + low

        val edge = size * 1.6f
        val place = PLACES[look.place]
        val x = if ("left" in place) edge else if ("right" in place) b.width - edge - wide else (b.width - wide) / 2
        val y = if ("Top" in place) edge else b.height - edge - tall
        val box = RectF(x, y, x + wide, y + tall)
        val right = "right" in place
        val middle = "centre" in place && !sign

        fun line(s: String, p: Paint, base: Float) {
            val at = x + lead + if (middle) (wide - p.measureText(s)) / 2 else if (right && !sign) wide - p.measureText(s) else 0f
            text(c, s, at, base, p, tint, box)
        }
        if (STYLES[look.style] == "Badge") {
            val pad = size * 0.7f
            val around = RectF(box).apply { inset(-pad, -pad * 0.6f) }
            c.drawRoundRect(around, around.height() / 2, around.height() / 2, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99101317.toInt() })
            c.drawRoundRect(around, around.height() / 2, around.height() / 2, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = size * 0.07f
                color = tint
                alpha = 200
            })
        }
        if (words != null) line(words, big, y + up)
        if (date != null) line(date, small, y + up + down + low - small.fontMetrics.descent * if (words != null) 1f else 0.6f)
        if (!sign) return
        // Our own sign: a lens with a light in it.
        val cy = box.centerY()
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = size * 0.16f
            color = tint
            setShadowLayer(size * if (glows()) 0.7f else 0.25f, 0f, 0f, if (glows()) glow(tint) else 0xA0000000.toInt())
        }
        c.drawCircle(x + r, cy, r, ring)
        c.drawCircle(x + r * 1.28f, cy - r * 0.28f, r * 0.3f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (tint == AMBER) Color.WHITE else AMBER })
    }

    private fun glows() = STYLES[look.style] in listOf("Glow", "Neon", "Edge glow")

    /** White letters glow warm, because white on white would not show. */
    private fun glow(tint: Int) = if (tint == Color.WHITE || tint == Color.BLACK) AMBER else tint

    private fun text(c: Canvas, s: String, x: Float, y: Float, p: Paint, tint: Int, box: RectF) {
        val em = p.textSize
        fun under(color: Int, width: Float, blur: Float, alpha: Int) = c.drawText(s, x, y, Paint(p).apply {
            style = Paint.Style.FILL_AND_STROKE
            strokeWidth = width * em
            strokeJoin = Paint.Join.ROUND
            this.color = color
            this.alpha = alpha
            if (blur > 0) maskFilter = BlurMaskFilter(blur * em, BlurMaskFilter.Blur.NORMAL)
        })
        val rim = if (tint == Color.BLACK) Color.WHITE else Color.BLACK
        when (STYLES[look.style]) {
            "Glow", "Edge glow" -> {
                under(Color.BLACK, 0.1f, 0.3f, 90)
                under(glow(tint), 0.22f, 0.55f, 220)
                under(glow(tint), 0.06f, 0.18f, 255)
                c.drawText(s, x, y, Paint(p).apply { color = tint })
            }
            "Neon" -> {
                // A dark wall behind the tube, the light around it, and the hot white inside.
                under(Color.BLACK, 0.3f, 0.5f, 120)
                under(glow(tint), 0.3f, 0.6f, 255)
                under(glow(tint), 0.14f, 0.12f, 255)
                c.drawText(s, x, y, Paint(p).apply { color = mix(glow(tint), Color.WHITE, 0.82f) })
            }
            "Outline" -> {
                under(rim, 0.05f, 0.14f, 120)
                c.drawText(s, x, y, Paint(p).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = em * 0.055f
                    strokeJoin = Paint.Join.ROUND
                    color = tint
                })
            }
            "Metal" -> {
                val base = if (tint == Color.WHITE) 0xFFC9CED6.toInt() else tint
                under(Color.BLACK, 0.06f, 0.1f, 170)
                c.drawText(s, x, y, Paint(p).apply {
                    shader = LinearGradient(
                        0f, y - em * 0.8f, 0f, y + em * 0.12f,
                        intArrayOf(mix(base, Color.WHITE, 0.75f), base, mix(base, Color.BLACK, 0.45f), mix(base, Color.WHITE, 0.6f), base),
                        floatArrayOf(0f, 0.38f, 0.52f, 0.6f, 1f), Shader.TileMode.CLAMP,
                    )
                })
            }
            "Rainbow" -> {
                under(Color.BLACK, 0.12f, 0.12f, 130)
                c.drawText(s, x, y, Paint(p).apply {
                    shader = LinearGradient(
                        box.left, 0f, box.right, 0f,
                        intArrayOf(0xFFFF6B8B.toInt(), 0xFFFFB454.toInt(), 0xFFFFF07A.toInt(), 0xFF7CF2B0.toInt(), 0xFF6EC8FF.toInt(), 0xFFC58BFF.toInt()),
                        null, Shader.TileMode.CLAMP,
                    )
                })
            }
            "Badge" -> c.drawText(s, x, y, Paint(p).apply { color = if (tint == Color.BLACK) Color.WHITE else tint })
            else -> {
                // A thin rim, readable on snow and at night.
                under(rim, 0.05f, 0.16f, 110)
                c.drawText(s, x, y, Paint(p).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = em * 0.1f
                    color = rim
                    alpha = 0x73
                })
                c.drawText(s, x, y, Paint(p).apply { color = tint; alpha = 0xF2 })
            }
        }
    }

    /** Light that runs along the border of the picture. */
    private fun edges(c: Canvas, w: Int, h: Int, tint: Int) {
        val u = minOf(w, h) / 100f
        val box = RectF(u * 1.5f, u * 1.5f, w - u * 1.5f, h - u * 1.5f)
        fun ring(width: Float, blur: Float, color: Int, alpha: Int) = c.drawRoundRect(box, u * 3, u * 3, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = width * u
            this.color = color
            this.alpha = alpha
            if (blur > 0) maskFilter = BlurMaskFilter(blur * u, BlurMaskFilter.Blur.NORMAL)
        })
        ring(3.2f, 3f, glow(tint), 190)
        ring(1f, 0.6f, glow(tint), 255)
        ring(0.35f, 0f, mix(glow(tint), Color.WHITE, 0.8f), 255)
    }

    class Font(val name: String, val family: String, val style: Int = Typeface.NORMAL, val scale: Float = 1f)

    companion object {
        val STYLES = listOf("Classic", "Glow", "Neon", "Edge glow", "Metal", "Rainbow", "Outline", "Badge")
        val FONTS = listOf(
            Font("Clean", "sans-serif-medium"), Font("Signature", "cursive", Typeface.BOLD, 1.35f), Font("Elegant", "serif", Typeface.ITALIC, 1.1f),
            Font("Classic", "serif", Typeface.BOLD), Font("Playful", "casual", Typeface.BOLD, 1.1f), Font("Strong", "sans-serif-black"),
            Font("Narrow", "sans-serif-condensed", Typeface.BOLD, 1.1f), Font("Light", "sans-serif-light", Typeface.NORMAL, 1.05f),
            Font("Capitals", "sans-serif-smallcaps", Typeface.NORMAL, 1.1f), Font("Typewriter", "monospace", Typeface.NORMAL, 0.95f),
        )
        val TINTS = listOf(
            "White" to Color.WHITE, "Gold" to AMBER, "Pink" to 0xFFFF7EB6.toInt(), "Red" to RED, "Blue" to 0xFF5CB8FF.toInt(),
            "Mint" to 0xFF7CF2C0.toInt(), "Violet" to 0xFFB990FF.toInt(), "Black" to Color.BLACK,
        )
        val PLACES = listOf("Bottom left", "Bottom centre", "Bottom right", "Top left", "Top centre", "Top right")
        val SIZES = listOf("Small", "Medium", "Large", "Huge")
        private val SCALE = floatArrayOf(0.75f, 1f, 1.5f, 2.2f)

        fun face(i: Int): Typeface = Typeface.create(FONTS[i].family, FONTS[i].style)

        private fun mix(a: Int, b: Int, t: Float): Int = Color.rgb(
            (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(), (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt(),
        )

        fun mine(passcode: String) = "own|$passcode"

        fun of(p: Prefs) = Stamp(
            name = p.watermark and 1 != 0, time = p.watermark and 2 != 0,
            author = p.author, passcode = p.passcode, hidden = p.hiddenMark, look = p.markLook,
        )
    }
}
