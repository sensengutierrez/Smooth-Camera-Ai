package io.github.sensengutierrez.lumacam

import kotlin.math.abs
import kotlin.math.pow

/** Product photos: white that is white, and a clean backdrop behind the cut-out subject. */
object Studio {
    class Backdrop(val title: String, val colour: Int?)

    /** The first one keeps the real background, blurred. */
    val BACKDROPS = listOf(
        Backdrop("Blur", null), Backdrop("White", 0xFFFAFAFA.toInt()), Backdrop("Cream", 0xFFF3E9DA.toInt()),
        Backdrop("Blush", 0xFFF2D9D5.toInt()), Backdrop("Sage", 0xFFCFDACB.toInt()),
    )

    /**
     * Gains for red, green and blue that take the colour of the lamps out of a picture. Pale things - petals, paper,
     * walls, stone - show that colour best, the brighter the better. [count] pixels are looked at, from [pixel].
     */
    fun white(count: Int, pixel: (Int) -> Int): FloatArray {
        val sum = DoubleArray(3)
        var all = 0.0
        for (i in 0 until count) {
            val p = pixel(i)
            val r = p ushr 16 and 255
            val g = p ushr 8 and 255
            val b = p and 255
            val mx = maxOf(r, g, b)
            val sat = (mx - minOf(r, g, b)) / (mx + 1f)
            if (mx !in 90..248 || sat > 0.42f) continue
            val k = (mx / 255.0).pow(3) * (1 - sat / 0.42)
            sum[0] += r * k
            sum[1] += g * k
            sum[2] += b * k
            all += k
        }
        if (all < count * 0.01) return floatArrayOf(1f, 1f, 1f)
        val grey = 0.3 * sum[0] + 0.59 * sum[1] + 0.11 * sum[2]
        val gain = FloatArray(3) { (grey / sum[it]).pow(0.8).toFloat().coerceIn(0.75f, 1.4f) }
        // Nothing may get darker for it.
        val k = 1 / (0.3f * gain[0] + 0.59f * gain[1] + 0.11f * gain[2])
        return FloatArray(3) { gain[it] * maxOf(1f, k) }
    }

    fun white(img: Pix): FloatArray = Bands.shrink(img, 240).let { s -> white(s.px.size) { s.px[it] } }

    fun balance(img: Pix, gain: FloatArray) {
        val table = Array(3) { c ->
            IntArray(256) { v ->
                val x = v * gain[c]
                // Bright tones bend towards white instead of being cut off in one channel.
                (if (x <= 215) x else 255 - 40 * kotlin.math.exp((215 - x) / 40f)).toInt().coerceIn(0, 255)
            }
        }
        each(img) { p, _, _ ->
            val r = p ushr 16 and 255
            val g = p ushr 8 and 255
            val b = p and 255
            // What is burnt out is white already and must not turn blue.
            val k = smooth(0.86f, 1f, minOf(r, g, b) / 255f)
            rgb(table[0][r] * (1 - k) + r * k, table[1][g] * (1 - k) + g * k, table[2][b] * (1 - k) + b * k)
        }
    }

    private fun each(img: Pix, f: (Int, Int, Int) -> Int) {
        val w = img.w
        Bands.run(img.h, 32, { IntArray(w * 32) }) { buf, y0, rows ->
            img.read(y0, rows, buf)
            for (i in 0 until rows * w) buf[i] = f(buf[i], i % w, y0 + i / w)
            img.write(y0, rows, buf)
        }
    }

    /** Puts the subject in front of [colour], with a soft shadow so that it does not float. */
    fun place(img: Pix, cut: Portrait.Cut, colour: Int) {
        val low = Bands.shrink(img, 900)
        val lw = low.w
        val lh = low.h
        val alpha = Plane(lw, lh, FloatArray(lw * lh) { cut.at(it % lw, it / lw, lw, lh, low.px[it]) })
        // The subject's own colours carried outwards over its rim: there the photo is mixed with the old background.
        val sure = Plane(lw, lh, FloatArray(lw * lh) { smooth(0.9f, 1f, alpha.v[it]) + 1e-5f })
        val own = Array(3) { c -> Plane(lw, lh, FloatArray(lw * lh) { (low.px[it] ushr (16 - 8 * c) and 255) * sure.v[it] }) }
        val r = maxOf(1, lw / 260)
        sure.blur(r)
        for (p in own) {
            p.blur(r)
            for (i in p.v.indices) p.v[i] /= sure.v[i]
        }
        val near = Plane(lw, lh, alpha.v.clone()).blur(maxOf(1, lw / 70))
        val wide = Plane(lw, lh, alpha.v.clone()).blur(maxOf(1, lw / 22))
        val w = img.w
        val h = img.h
        val drop = h / 55
        each(img) { p, x, y ->
            val a = cut.at(x, y, w, h, p)
            if (a >= 0.998f) return@each p
            val shade = 1 - 0.20f * near.at(x, maxOf(0, y - drop / 2), w, h) - 0.20f * wide.at(x, maxOf(0, y - drop), w, h) -
                0.035f * smooth(0.35f, 1f, y / h.toFloat())
            val rim = 1 - smooth(0.85f, 1f, a)
            fun mix(s: Int, c: Int): Float {
                val v = (p ushr s and 255).toFloat()
                return (v + (own[c].at(x, y, w, h) - v) * rim) * a + (colour ushr s and 255) * shade * (1 - a)
            }
            rgb(mix(16, 0), mix(8, 1), mix(0, 2))
        }
    }
}
