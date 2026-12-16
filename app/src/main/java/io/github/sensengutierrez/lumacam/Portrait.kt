package io.github.sensengutierrez.lumacam

/** Blurs everything the person mask does not cover. */
object Portrait {
    /** [mask] is 1 on the person. [strength] 0..1. Works in place. */
    fun blurBackground(img: Pix, mask: Plane, strength: Float) {
        val low = Bands.shrink(img, 900)
        val n = low.px.size
        // Background only, so that the person does not bleed into the blur around them.
        val weight = Plane(low.w, low.h)
        val c = Array(3) { Plane(low.w, low.h) }
        for (i in 0 until n) {
            val bg = 1 - smooth(0.15f, 0.6f, mask.at(i % low.w, i / low.w, low.w, low.h))
            val k = bg + 0.002f
            weight.v[i] = k
            val p = low.px[i]
            for (j in 0..2) {
                // Squared values let lights bloom as they do in a real lens.
                val v = (p ushr (16 - 8 * j) and 255) / 255f
                c[j].v[i] = v * v * k
            }
        }
        val radius = maxOf(1, (low.w.coerceAtMost(low.h) * (0.006f + 0.026f * strength)).toInt())
        weight.blur(radius)
        for (p in c) {
            p.blur(radius)
            for (i in 0 until n) p.v[i] = kotlin.math.sqrt(p.v[i] / weight.v[i].coerceAtLeast(1e-6f)) * 255f
        }
        val w = img.w
        val h = img.h
        Bands.run(h, 32, { IntArray(w * 32) }) { buf, y0, rows ->
            img.read(y0, rows, buf)
            for (i in 0 until rows * w) {
                val x = i % w
                val y = y0 + i / w
                val m = smooth(0.35f, 0.75f, mask.at(x, y, w, h))
                if (m >= 0.999f) continue
                val p = buf[i]
                buf[i] = rgb(
                    (p ushr 16 and 255) * m + c[0].at(x, y, w, h) * (1 - m),
                    (p ushr 8 and 255) * m + c[1].at(x, y, w, h) * (1 - m),
                    (p and 255) * m + c[2].at(x, y, w, h) * (1 - m),
                )
            }
            img.write(y0, rows, buf)
        }
    }
}
