package io.github.sensengutierrez.lumacam

import kotlin.math.sqrt

/** Blurs what is not in focus. */
object Portrait {
    /** Keeps the AI's subject sharp. [mask] is 1 on the subject. [strength] 0..1. Works in place. */
    fun blurAround(img: Pix, mask: Plane, strength: Float) {
        val guide = Bands.shrink(img, 720)
        val fitted = Plane(guide.w, guide.h, FloatArray(guide.px.size) {
            mask.at(it % guide.w, it / guide.w, guide.w, guide.h)
        })
        val edge = EdgeMask.fit(fitted, EdgeMask.lumaOf(guide), maxOf(1, guide.w / 180), 0.0012f)
        blur(img, strength) { x, y, w, h, p ->
            // The guided outline decides at the rim; well inside or outside the AI's own answer holds.
            val m = fitted.at(x, y, w, h)
            val e = edge.at(x, y, w, h, luma(p))
            val rim = 1 - smooth(0.3f, 0.5f, kotlin.math.abs(m - 0.5f))
            smooth(0.3f, 0.7f, m + (e - m) * rim)
        }
    }

    /** Keeps a round area sharp; no AI involved. */
    fun blurOutside(img: Pix, fx: Float, fy: Float, size: Float, strength: Float) {
        val aspect = img.w.toFloat() / img.h
        blur(img, strength) { x, y, w, h, _ ->
            Masks.focus(fx, fy, size, (x + 0.5f) / w, (y + 0.5f) / h, aspect)
        }
    }

    private fun blur(img: Pix, strength: Float, sharp: (Int, Int, Int, Int, Int) -> Float) {
        if (strength <= 0f) return
        val low = Bands.shrink(img, 900)
        val n = low.px.size
        // Background only, so that the subject does not bleed into the blur around it.
        val weight = Plane(low.w, low.h)
        val c = Array(3) { Plane(low.w, low.h) }
        for (i in 0 until n) {
            val p = low.px[i]
            val k = 1 - smooth(0.02f, 0.5f, sharp(i % low.w, i / low.w, low.w, low.h, p)) + 0.002f
            weight.v[i] = k
            for (j in 0..2) {
                // Squared values let lights bloom as they do in a real lens.
                val v = (p ushr (16 - 8 * j) and 255) / 255f
                c[j].v[i] = v * v * k
            }
        }
        val radius = maxOf(1, (minOf(low.w, low.h) * (0.003f + 0.029f * strength)).toInt())
        weight.blur(radius)
        for (p in c) {
            p.blur(radius)
            for (i in 0 until n) p.v[i] = sqrt(p.v[i] / weight.v[i].coerceAtLeast(1e-6f)) * 255f
        }
        val w = img.w
        val h = img.h
        Bands.run(h, 32, { IntArray(w * 32) }) { buf, y0, rows ->
            img.read(y0, rows, buf)
            for (i in 0 until rows * w) {
                val x = i % w
                val y = y0 + i / w
                val p = buf[i]
                val m = sharp(x, y, w, h, p)
                if (m >= 0.999f) continue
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
