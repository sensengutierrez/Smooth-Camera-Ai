package io.github.sensengutierrez.lumacam

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Finds out how crooked a picture is. Angles are in degrees; positive means that the scene leans clockwise. */
object Level {
    const val MOST = 9f

    /**
     * The angle to take out of a picture, 0 for none. [roll] comes from gravity and is null when the phone looked too
     * far up or down for it to mean anything; then only the [lines] in the picture count.
     */
    fun choose(roll: Float?, lines: Float?): Float {
        val a = when {
            roll == null -> lines ?: 0f
            abs(roll) > MOST -> 0f // held like that on purpose
            lines != null && abs(lines - roll) < 2f -> lines // the same thing, measured more finely
            else -> roll
        }
        return if (abs(a) in 0.3f..MOST) a else 0f
    }

    /** The common lean of the straight edges in [pix], or null when they do not agree on one. */
    fun lines(pix: ArrayPix): Float? {
        val s = if (maxOf(pix.w, pix.h) > 640) Bands.shrink(pix, 640) else pix
        val w = s.w
        val h = s.h
        val lum = Plane(w, h, FloatArray(w * h) { luma(s.px[it]) }).blur(1).v
        // Directions fold together every 90 degrees: uprights and levels lean alike.
        val bins = FloatArray(360)
        var all = 0f
        val xx = Plane(w, h)
        val yy = Plane(w, h)
        val xy = Plane(w, h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = (lum[i - w + 1] + 2 * lum[i + 1] + lum[i + w + 1]) - (lum[i - w - 1] + 2 * lum[i - 1] + lum[i + w - 1])
            val gy = (lum[i + w - 1] + 2 * lum[i + w] + lum[i + w + 1]) - (lum[i - w - 1] + 2 * lum[i - w] + lum[i - w + 1])
            val g = hypot(gx, gy)
            if (g < 0.12f) continue
            val k = minOf(1f, 0.8f / g) // the hardest edges should not have all the say
            xx.v[i] = gx * gx * k
            yy.v[i] = gy * gy * k
            xy.v[i] = gx * gy * k
        }
        // The direction of an edge shows over a stretch of it; single pixels only see the steps it is drawn with.
        for (p in listOf(xx, yy, xy)) p.blur(4)
        for (i in xx.v.indices) {
            val sum = xx.v[i] + yy.v[i]
            if (sum < 0.002f) continue
            val one = hypot(xx.v[i] - yy.v[i], 2 * xy.v[i])
            val a = (0.5 * atan2(2 * xy.v[i], xx.v[i] - yy.v[i]) * 180 / PI + 360) % 90 // 0..90
            val k = one * one / sum // corners and grain have no single direction
            bins[(a * 4).toInt().coerceIn(0, 359)] += k
            all += k
        }
        if (all < w * h * 0.0004f) return null
        fun near(b: Int, r: Int) = (-r..r).sumOf { bins[Math.floorMod(b + it, 360)].toDouble() }.toFloat()
        val reach = (MOST * 4).toInt()
        val top = (-reach..reach).maxByOrNull { near(it, 3) } ?: return null
        val peak = near(top, 4)
        // Nine bins of 360 hold a fortieth of evenly spread edges.
        if (peak < all * 0.16f) return null
        // Something else is more straight than this: the picture is at an angle on purpose.
        val rival = (0 until 360).filter { abs((it - top + 180).mod(360) - 180) > 12 }.maxOf { near(it, 4) }
        if (rival > peak * 0.7f) return null
        var sum = 0f
        for (d in -5..5) sum += bins[Math.floorMod(top + d, 360)] * (top + d + 0.5f)
        return sum / near(top, 5) / 4
    }

    /** How much of both sides is left when a turned picture is cut to its old shape without empty corners. */
    fun keeps(w: Int, h: Int, degrees: Float): Float {
        val a = abs(degrees) * PI.toFloat() / 180
        return 1f / (cos(a) + sin(a) * maxOf(w.toFloat() / h, h.toFloat() / w))
    }
}
