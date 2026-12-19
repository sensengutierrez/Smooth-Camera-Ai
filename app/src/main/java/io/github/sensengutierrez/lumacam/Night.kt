package io.github.sensengutierrez.lumacam

import kotlin.math.abs

/** Night mode: averages several shots of the same scene, which removes noise but not detail. */
object Night {
    /** Folds [next] into [base], which already holds [count] shots. Moving things are taken from [base] alone. */
    fun add(base: Pix, next: Pix, count: Int) {
        val shift = Hdr.align(base, next)
        val a = Bands.shrink(base, 320)
        val b = Bands.shrink(next, 320)
        val scale = base.w.toFloat() / a.w
        val moved = Plane(a.w, a.h, FloatArray(a.px.size) {
            val x = (it % a.w + shift[0] / scale).toInt().coerceIn(0, a.w - 1)
            val y = (it / a.w + shift[1] / scale).toInt().coerceIn(0, a.h - 1)
            abs(luma(a.px[it]) - luma(b.px[y * a.w + x]))
        }).blur(2)
        // Even a little movement (a hand, a face) is kept out: a soft double edge looks worse than a little noise.
        val spread = Plane(a.w, a.h, FloatArray(a.px.size) { smooth(0.035f, 0.09f, moved.v[it]) }).blur(3)
        val trust = Plane(a.w, a.h, FloatArray(a.px.size) { 1 - minOf(1f, spread.v[it] * 2.5f) })
        val w = base.w
        val h = base.h
        class S { val a = IntArray(w * 32); val b = IntArray(w * 32) }
        Bands.run(h, 32, { S() }) { s, y0, rows ->
            base.read(y0, rows, s.a)
            Hdr.readShifted(next, shift, y0, rows, s.b)
            for (i in 0 until rows * w) {
                val k = trust.at(i % w, y0 + i / w, w, h) / (count + 1)
                if (k <= 0f) continue
                val p = s.a[i]
                val q = s.b[i]
                s.a[i] = rgb(
                    (p ushr 16 and 255) + ((q ushr 16 and 255) - (p ushr 16 and 255)) * k,
                    (p ushr 8 and 255) + ((q ushr 8 and 255) - (p ushr 8 and 255)) * k,
                    (p and 255) + ((q and 255) - (p and 255)) * k,
                )
            }
            base.write(y0, rows, s.a)
        }
    }
}
