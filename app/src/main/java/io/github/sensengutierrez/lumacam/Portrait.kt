package io.github.sensengutierrez.lumacam

import kotlin.math.sqrt

/** Blurs what is not in focus. */
object Portrait {
    /** A finished cut-out: how much of each pixel belongs to the subject, at any size. */
    class Cut(img: Pix, mask: Plane) {
        private val guide = Bands.shrink(img, 1000)
        private val fitted = Matte.refine(guide, mask)
        private val edge = EdgeMask.fit(fitted, EdgeMask.lumaOf(guide), maxOf(1, guide.w / 300), 0.003f)

        fun at(x: Int, y: Int, w: Int, h: Int, p: Int): Float {
            // The guided outline decides at the rim; well inside or outside the answer is clear.
            val m = fitted.at(x, y, w, h)
            if (m < 0.01f || m > 0.99f) return if (m > 0.5f) 1f else 0f
            val rim = 1 - smooth(0.3f, 0.48f, kotlin.math.abs(m - 0.5f))
            // Single bright or dark threads next to the outline must not count as subject: the guide only nudges.
            val e = edge.at(x, y, w, h, luma(p)).coerceIn(m - 0.4f, m + 0.4f)
            return smooth(0.18f, 0.82f, m + (e - m) * rim)
        }
    }

    /** Keeps the AI's subject sharp. [mask] is 1 on the subject. [strength] 0..1. Works in place. */
    fun blurAround(img: Pix, mask: Plane, strength: Float) = blurAround(img, Cut(img, mask), mask, strength)

    fun blurAround(img: Pix, cut: Cut, mask: Plane, strength: Float) =
        blur(img, strength, Distance(mask)) { x, y, w, h, p -> cut.at(x, y, w, h, p) }

    /**
     * A guess at how far away the background is, 0..1: what touches the subject is close to it, and the ground rises
     * in the picture as it gets further away.
     */
    class Distance(mask: Plane) {
        private val w = 96
        private val h = maxOf(1, mask.h * w / mask.w)
        private val far: Plane

        init {
            val d = FloatArray(w * h) { if (mask.at(it % w, it / w, w, h) > 0.5f) 0f else 1e6f }
            var foot = -1
            for (i in d.indices) if (d[i] == 0f) foot = maxOf(foot, i / w)
            fun pull(i: Int, j: Int, c: Float) {
                if (d[j] + c < d[i]) d[i] = d[j] + c
            }
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (x > 0) pull(i, i - 1, 1f)
                if (y > 0) pull(i, i - w, 1f)
                if (x > 0 && y > 0) pull(i, i - w - 1, 1.414f)
                if (x < w - 1 && y > 0) pull(i, i - w + 1, 1.414f)
            }
            for (y in h - 1 downTo 0) for (x in w - 1 downTo 0) {
                val i = y * w + x
                if (x < w - 1) pull(i, i + 1, 1f)
                if (y < h - 1) pull(i, i + w, 1f)
                if (x < w - 1 && y < h - 1) pull(i, i + w + 1, 1.414f)
                if (x > 0 && y < h - 1) pull(i, i + w - 1, 1.414f)
            }
            val side = minOf(w, h).toFloat()
            far = Plane(w, h, FloatArray(w * h) {
                val up = if (foot < 0) 1f else (foot - it / w).coerceAtLeast(0) / h.toFloat()
                (0.12f + 0.75f * minOf(1f, d[it] / (side * 0.45f)) + 0.6f * up).coerceIn(0f, 1f)
            }).blur(3)
        }

        fun at(x: Int, y: Int, w: Int, h: Int) = far.at(x, y, w, h)
    }

    /** Keeps a round area sharp; no AI involved. */
    fun blurOutside(img: Pix, fx: Float, fy: Float, size: Float, strength: Float) {
        val aspect = img.w.toFloat() / img.h
        blur(img, strength, null) { x, y, w, h, _ ->
            Masks.focus(fx, fy, size, (x + 0.5f) / w, (y + 0.5f) / h, aspect)
        }
    }

    private fun blur(img: Pix, strength: Float, distance: Distance?, sharp: (Int, Int, Int, Int, Int) -> Float) {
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
        fun level(r: Int): Array<Plane> {
            val k = Plane(low.w, low.h, weight.v.clone()).blur(r)
            return Array(3) { j ->
                Plane(low.w, low.h, c[j].v.clone()).blur(r).also { p ->
                    for (i in 0 until n) p.v[i] = sqrt(p.v[i] / k.v[i].coerceAtLeast(1e-6f)) * 255f
                }
            }
        }
        // Near the subject the blur is weaker; in between the two strengths are mixed.
        val wide = level(radius)
        val slight = if (distance == null) wide else level(maxOf(1, radius * 2 / 5))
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
                val t = distance?.at(x, y, w, h) ?: 1f
                fun soft(j: Int): Float {
                    val b = wide[j].at(x, y, w, h)
                    return if (t >= 1f) b else slight[j].at(x, y, w, h) * (1 - t) + b * t
                }
                buf[i] = rgb(
                    (p ushr 16 and 255) * m + soft(0) * (1 - m),
                    (p ushr 8 and 255) * m + soft(1) * (1 - m),
                    (p and 255) * m + soft(2) * (1 - m),
                )
            }
            img.write(y0, rows, buf)
        }
    }
}
