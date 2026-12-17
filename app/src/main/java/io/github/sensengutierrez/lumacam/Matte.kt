package io.github.sensengutierrez.lumacam

import kotlin.math.exp
import kotlin.math.ln

/**
 * Sharpens a rough cut-out with the colours of the picture. Every part of the picture learns which colours its piece of
 * the subject has and which its piece of the background, and uncertain spots near the outline go to the side whose
 * colours they share. Neighbours of the same colour are then settled together, so the outline falls on real edges.
 */
object Matte {
    private const val BINS = 16

    /** [rough] is 1 on the subject. The result has the size of [guide]. */
    fun refine(guide: ArrayPix, rough: Plane): Plane {
        val w = guide.w
        val h = guide.h
        val n = w * h
        val first = Plane(w, h, FloatArray(n) { rough.at(it % w, it / w, w, h) })
        // Only where the cut-out itself is undecided may anything change: a finder that is sure is nearly always right,
        // and a better one is undecided in a narrower rim.
        val near = Plane(w, h, first.v.clone()).blur(maxOf(1, w / 500))
        val colours = Colours(guide, near)
        val next = FloatArray(n)
        for (i in 0 until n) {
            val s = near.v[i]
            next[i] = if (sure(s)) (if (s > 0.5f) 1f else 0f) else {
                val colour = logit(colours.subject(i % w, i / w, guide.px[i]))
                1 / (1 + exp(-(COLOUR * colour + PLACE * logit(first.v[i]))))
            }
        }
        // Same-coloured neighbours decide together; then single spikes are rounded off.
        var p = Plane(w, h, next)
        repeat(3) { p = agree(guide, p, near) }
        val even = Plane(w, h, p.v.clone()).blur(maxOf(1, w / 400))
        return Plane(w, h, FloatArray(n) {
            if (sure(near.v[it])) p.v[it] else smooth(0.15f, 0.85f, 0.4f * p.v[it] + 0.6f * even.v[it])
        })
    }

    private const val COLOUR = 0.8f
    private const val PLACE = 1.4f
    private fun sure(s: Float) = s > 0.97f || s < 0.03f

    /** Averages every doubtful spot with its surroundings, listening mostly to spots of the same colour. */
    private fun agree(guide: ArrayPix, p: Plane, near: Plane): Plane {
        val w = p.w
        val h = p.h
        val out = p.v.clone()
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (sure(near.v[i])) continue
            val c = guide.px[i]
            val r = c ushr 16 and 255
            val g = c ushr 8 and 255
            val b = c and 255
            var sum = 0f
            var all = 0f
            for (dy in -5..5) {
                val yy = y + dy
                if (yy < 0 || yy >= h) continue
                for (dx in -5..5) {
                    val xx = x + dx
                    if (xx < 0 || xx >= w) continue
                    val j = yy * w + xx
                    val q = guide.px[j]
                    val dr = (q ushr 16 and 255) - r
                    val dg = (q ushr 8 and 255) - g
                    val db = (q and 255) - b
                    val k = 1f / (1f + (dr * dr + dg * dg + db * db) / 250f) * 1f / (6f + dx * dx + dy * dy)
                    sum += p.v[j] * k
                    all += k
                }
            }
            out[i] = sum / all
        }
        return Plane(w, h, out)
    }

    private fun logit(p: Float) = ln(p.coerceIn(0.03f, 0.97f) / (1 - p.coerceIn(0.03f, 0.97f)))

    /** Colour statistics on a coarse grid of overlapping tiles. [near] is the softened outline. */
    private class Colours(private val guide: ArrayPix, near: Plane) {
        private val w = guide.w
        private val h = guide.h
        private val step = maxOf(24, w / 10)
        private val cols = w / step + 2
        private val rows = h / step + 2
        private val tables = arrayOfNulls<FloatArray>(cols * rows)

        init {
            for (r in 0 until rows) for (c in 0 until cols) tables[r * cols + c] = learn(c * step, r * step, near)
        }

        private fun bin(p: Int) = ((p ushr 16 and 255) * BINS / 256 * BINS + (p ushr 8 and 255) * BINS / 256) * BINS + (p and 255) * BINS / 256

        /** How strongly each colour speaks for the subject here, or null where there is no outline. */
        private fun learn(cx: Int, cy: Int, near: Plane): FloatArray? {
            val fg = FloatArray(BINS * BINS * BINS)
            val bg = FloatArray(fg.size)
            var nf = 0
            var nb = 0
            val reach = step * 3 / 2
            for (y in maxOf(0, cy - reach) until minOf(h, cy + reach) step 2) {
                for (x in maxOf(0, cx - reach) until minOf(w, cx + reach) step 2) {
                    val s = near.v[y * w + x]
                    if (s > 0.9f) {
                        fg[bin(guide.px[y * w + x])]++
                        nf++
                    } else if (s < 0.1f) {
                        bg[bin(guide.px[y * w + x])]++
                        nb++
                    }
                }
            }
            if (nf < 60 || nb < 60) return null
            soften(fg)
            soften(bg)
            return FloatArray(fg.size) {
                val f = fg[it] / nf
                val b = bg[it] / nb
                // A little of both everywhere keeps unseen colours undecided.
                (f + 2e-4f) / (f + b + 4e-4f)
            }
        }

        /** Spreads counts to neighbouring colours. */
        private fun soften(t: FloatArray) {
            for (stride in intArrayOf(1, BINS, BINS * BINS)) {
                val was = t.clone()
                for (i in t.indices) {
                    val k = i / stride % BINS
                    t[i] = was[i] * 0.5f + (if (k > 0) was[i - stride] else was[i]) * 0.25f + (if (k < BINS - 1) was[i + stride] else was[i]) * 0.25f
                }
            }
        }

        fun subject(x: Int, y: Int, p: Int): Float {
            val gx = x.toFloat() / step
            val gy = y.toFloat() / step
            val c = gx.toInt()
            val r = gy.toInt()
            val b = bin(p)
            var sum = 0f
            var all = 0f
            for (dy in 0..1) for (dx in 0..1) {
                val t = tables[(r + dy) * cols + c + dx] ?: continue
                val k = (if (dx == 0) 1 - (gx - c) else gx - c) * (if (dy == 0) 1 - (gy - r) else gy - r)
                sum += t[b] * k
                all += k
            }
            return if (all < 0.05f) 0.5f else sum / all
        }
    }
}
