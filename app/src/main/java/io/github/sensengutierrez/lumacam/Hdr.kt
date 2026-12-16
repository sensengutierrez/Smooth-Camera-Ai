package io.github.sensengutierrez.lumacam

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/** Merges a normal, a darker and a brighter shot: skies come from the dark one, shadows from the bright one. */
object Hdr {
    /** Writes the result into [base]. The EV values are relative to the normal shot. */
    fun fuse(base: Pix, under: Pix, underEv: Float, over: Pix, overEv: Float) {
        val small = Bands.shrink(base, 320)
        val su = Bands.shrink(under, 320)
        val so = Bands.shrink(over, 320)
        val shiftU = align(base, under)
        val shiftO = align(base, over)
        val n = small.px.size
        val wu = Plane(small.w, small.h)
        val wo = Plane(small.w, small.h)
        val scale = base.w.toFloat() / small.w
        for (i in 0 until n) {
            val x = i % small.w
            val y = i / small.w
            val p = small.px[i]
            val l = luma(p)
            val top = maxOf(p ushr 16 and 255, p ushr 8 and 255, p and 255) / 255f
            fun other(s: ArrayPix, shift: IntArray): Int {
                val sx = (x + (shift[0] / scale).toInt()).coerceIn(0, s.w - 1)
                val sy = (y + (shift[1] / scale).toInt()).coerceIn(0, s.h - 1)
                return s.px[sy * s.w + sx]
            }
            wu.v[i] = maxOf(smooth(0.6f, 0.92f, l), smooth(0.85f, 1f, top) * 0.7f) * same(p, other(su, shiftU), underEv)
            wo.v[i] = (1 - smooth(0.06f, 0.42f, l)) * 0.85f * same(p, other(so, shiftO), overEv)
        }
        val radius = maxOf(2, small.w / 60)
        wu.blur(radius)
        wo.blur(radius)
        // Pull both frames part of the way towards the normal brightness, so the mix looks natural.
        val gu = lift(-underEv * 0.45f)
        val go = lift(-overEv * 0.35f)
        val w = base.w
        val h = base.h
        class S { val a = IntArray(w * 32); val b = IntArray(w * 32); val c = IntArray(w * 32) }
        Bands.run(h, 32, { S() }) { s, y0, rows ->
            base.read(y0, rows, s.a)
            readShifted(under, shiftU, y0, rows, s.b)
            readShifted(over, shiftO, y0, rows, s.c)
            for (i in 0 until rows * w) {
                val x = i % w
                val y = y0 + i / w
                val a = s.a[i]
                var u = wu.at(x, y, w, h)
                var o = wo.at(x, y, w, h)
                val sum = u + o
                if (sum > 1f) {
                    u /= sum
                    o /= sum
                }
                val m = 1 - u - o
                val b = s.b[i]
                val c = s.c[i]
                s.a[i] = rgb(
                    (a ushr 16 and 255) * m + gu[b ushr 16 and 255] * u + go[c ushr 16 and 255] * o,
                    (a ushr 8 and 255) * m + gu[b ushr 8 and 255] * u + go[c ushr 8 and 255] * o,
                    (a and 255) * m + gu[b and 255] * u + go[c and 255] * o,
                )
            }
            base.write(y0, rows, s.a)
        }
    }

    private fun lift(ev: Float) = FloatArray(256) { toSrgb(TO_LINEAR[it] * 2f.pow(ev)) * 255f }

    /** 1 where the other shot shows the same thing, 0 where something moved. Clipped areas cannot be judged. */
    private fun same(p: Int, q: Int, ev: Float): Float {
        val lp = luma(p)
        if (lp > 0.93f || lp < 0.03f) return 1f
        val a = TO_LINEAR[(lp * 255).toInt()] * 2f.pow(ev)
        val b = TO_LINEAR[(luma(q) * 255).toInt().coerceIn(0, 255)]
        if (a > 0.85f && b > 0.7f) return 1f
        return 1 - smooth(0.9f, 1.8f, abs(ln((a + 0.01f) / (b + 0.01f))))
    }

    private fun readShifted(p: Pix, shift: IntArray, y0: Int, rows: Int, out: IntArray) {
        val line = IntArray(p.w)
        for (j in 0 until rows) {
            p.read((y0 + j + shift[1]).coerceIn(0, p.h - 1), 1, line)
            val o = j * p.w
            for (x in 0 until p.w) out[o + x] = line[(x + shift[0]).coerceIn(0, p.w - 1)]
        }
    }

    /**
     * Hand-shake between two shots as a full-resolution offset, by median threshold bitmaps: splitting each picture
     * at its own median gives the same pattern whatever the exposure.
     */
    fun align(a: Pix, b: Pix): IntArray {
        var pa = Bands.shrink(a, 1600)
        var pb = Bands.shrink(b, 1600)
        val scale = a.w.toFloat() / pa.w
        val levels = ArrayList<Pair<ArrayPix, ArrayPix>>()
        while (true) {
            levels += pa to pb
            if (minOf(pa.w, pa.h) < 80) break
            pa = Bands.shrink(pa, (maxOf(pa.w, pa.h) + 1) / 2)
            pb = Bands.shrink(pb, (maxOf(pb.w, pb.h) + 1) / 2)
        }
        var dx = 0
        var dy = 0
        for ((x, y) in levels.asReversed()) {
            dx *= 2
            dy *= 2
            val (ma, ka) = threshold(x)
            val (mb, kb) = threshold(y)
            var best = Float.MAX_VALUE
            var bx = dx
            var by = dy
            for (oy in -2..2) for (ox in -2..2) {
                val e = mismatch(ma, ka, mb, kb, x.w, x.h, dx + ox, dy + oy) + 0.0002f * (abs(ox) + abs(oy))
                if (e < best) {
                    best = e
                    bx = dx + ox
                    by = dy + oy
                }
            }
            dx = bx
            dy = by
        }
        return intArrayOf((dx * scale).toInt(), (dy * scale).toInt())
    }

    private fun threshold(p: ArrayPix): Pair<BooleanArray, BooleanArray> {
        val hist = IntArray(256)
        val l = IntArray(p.px.size) { (luma(p.px[it]) * 255).toInt().also { v -> hist[v]++ } }
        var sum = 0
        var median = 0
        while (median < 255) {
            sum += hist[median]
            if (sum >= l.size / 2) break
            median++
        }
        return BooleanArray(l.size) { l[it] > median } to BooleanArray(l.size) { abs(l[it] - median) > 4 }
    }

    private fun mismatch(
        a: BooleanArray, ka: BooleanArray, b: BooleanArray, kb: BooleanArray, w: Int, h: Int, dx: Int, dy: Int,
    ): Float {
        var bad = 0
        var all = 0
        for (y in maxOf(0, -dy) until minOf(h, h - dy)) {
            val oa = y * w
            val ob = (y + dy) * w + dx
            for (x in maxOf(0, -dx) until minOf(w, w - dx)) {
                all++
                if (a[oa + x] != b[ob + x] && ka[oa + x] && kb[ob + x]) bad++
            }
        }
        return if (all == 0) 1f else bad.toFloat() / all
    }
}
