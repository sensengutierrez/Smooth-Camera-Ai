package io.github.sensengutierrez.lumacam

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Picture effects that are drawn over the whole photo. Those marked [ai] need the person or thing to be found first. */
enum class Art(val title: String, val hint: String, val ai: Boolean = false) {
    NONE("None", "photo"),
    PENCIL("Pencil", "sketch"),
    COLOR_PENCIL("Colour pencil", "sketch"),
    INK("Ink", "black lines"),
    COMIC("Comic", "cartoon"),
    WATERCOLOR("Watercolour", "painted"),
    NEON("Neon", "glowing lines"),
    POP("Colour pop", "AI · grey world", true),
    SKETCH_WORLD("Sketch world", "AI · you in colour", true),
    DREAM("Dream glow", "AI · soft glow", true),
    SPOTLIGHT("Spotlight", "AI · dark around", true),
    ;

    companion object {
        /**
         * Draws [art] into [img]. [subject] says where the person or thing is (1) and is needed for the AI ones; without it
         * they fall back to the whole picture.
         */
        fun apply(img: ArrayPix, art: Art, subject: Plane?) {
            if (art == NONE) return
            val w = img.w
            val h = img.h
            val n = w * h
            val r = FloatArray(n)
            val g = FloatArray(n)
            val b = FloatArray(n)
            for (i in 0 until n) {
                val p = img.px[i]
                r[i] = (p ushr 16 and 255) / 255f
                g[i] = (p ushr 8 and 255) / 255f
                b[i] = (p and 255) / 255f
            }
            val y = FloatArray(n) { 0.299f * r[it] + 0.587f * g[it] + 0.114f * b[it] }
            val unit = max(1, min(w, h) / 360)
            val mask = subject?.let { m -> FloatArray(n) { smooth(0.3f, 0.7f, m.at(it % w, it / w, w, h)) } }
            fun keep(i: Int) = mask?.get(i) ?: 0f
            fun put(i: Int, rr: Float, gg: Float, bb: Float) {
                img.px[i] = rgb(rr * 255, gg * 255, bb * 255)
            }
            when (art) {
                NONE -> Unit
                PENCIL, COLOR_PENCIL, SKETCH_WORLD -> {
                    val s = pencil(y, w, h, unit)
                    for (i in 0 until n) {
                        val v = s[i]
                        val k = keep(i)
                        when (art) {
                            PENCIL -> put(i, v * 0.985f, v * 0.975f, v * 0.955f)
                            COLOR_PENCIL -> {
                                // Paper shows through where the pencil is light.
                                val t = 0.75f * (1 - v) + 0.25f
                                put(i, v * (1 - t + t * lift(r[i])), v * (1 - t + t * lift(g[i])), v * (1 - t + t * lift(b[i])))
                            }
                            else -> put(i, mix(v * 0.985f, r[i], k), mix(v * 0.975f, g[i], k), mix(v * 0.955f, b[i], k))
                        }
                    }
                }
                INK -> {
                    val s = pencil(y, w, h, unit)
                    for (i in 0 until n) {
                        val v = smooth(0.5f, 0.82f, s[i])
                        put(i, 0.07f + 0.9f * v, 0.07f + 0.89f * v, 0.08f + 0.86f * v)
                    }
                }
                COMIC -> {
                    val cr = Plane(w, h, r.clone()).blur(unit * 3).v
                    val cg = Plane(w, h, g.clone()).blur(unit * 3).v
                    val cb = Plane(w, h, b.clone()).blur(unit * 3).v
                    val line = edges(y, w, h, unit + 1)
                    for (i in 0 until n) {
                        // Flat bands of light, the colour itself kept and made a little stronger, and ink outlines.
                        val e = 1 - smooth(0.07f, 0.17f, line[i])
                        val l = (0.299f * cr[i] + 0.587f * cg[i] + 0.114f * cb[i]).coerceAtLeast(0.02f)
                        val k = poster(l) / l
                        fun c(v: Float) = (poster(l) + (v - l) * 1.1f * minOf(1f, k)).coerceIn(0f, 1f) * e
                        put(i, c(cr[i]), c(cg[i]), c(cb[i]))
                    }
                }
                WATERCOLOR -> {
                    val cr = Plane(w, h, r.clone()).blur(unit * 3).v
                    val cg = Plane(w, h, g.clone()).blur(unit * 3).v
                    val cb = Plane(w, h, b.clone()).blur(unit * 3).v
                    val line = edges(y, w, h, unit * 2)
                    val grain = paper(w, h, unit * 3)
                    for (i in 0 until n) {
                        // Pigment pools at edges and fades towards white paper.
                        val e = 1 - 0.35f * smooth(0.03f, 0.2f, line[i])
                        val p = 0.93f + 0.07f * grain[i]
                        put(i, wash(cr[i]) * e * p, wash(cg[i]) * e * p, wash(cb[i]) * e * p)
                    }
                }
                NEON -> {
                    val line = edges(y, w, h, unit)
                    val glow = Plane(w, h, line.clone()).blur(unit * 6).v
                    val hr = Plane(w, h, r.clone()).blur(unit * 3).v
                    val hg = Plane(w, h, g.clone()).blur(unit * 3).v
                    val hb = Plane(w, h, b.clone()).blur(unit * 3).v
                    for (i in 0 until n) {
                        // Every line glows in the colour of what it outlines, made brighter.
                        val m = max(hr[i], max(hg[i], hb[i])).coerceAtLeast(0.05f)
                        val k = smooth(0.04f, 0.18f, line[i]) + 2.5f * glow[i]
                        val base = 0.06f * y[i]
                        put(i, base + k * (0.25f + 0.75f * hr[i] / m), base + k * (0.25f + 0.75f * hg[i] / m), base + k * (0.35f + 0.65f * hb[i] / m))
                    }
                }
                POP -> for (i in 0 until n) {
                    val k = keep(i)
                    val v = y[i] * 0.97f
                    put(i, mix(v, r[i], k), mix(v, g[i], k), mix(v, b[i], k))
                }
                DREAM -> {
                    val big = unit * 10
                    val br = Plane(w, h, FloatArray(n) { r[it] * r[it] }).blur(big).v
                    val bg = Plane(w, h, FloatArray(n) { g[it] * g[it] }).blur(big).v
                    val bb = Plane(w, h, FloatArray(n) { b[it] * b[it] }).blur(big).v
                    for (i in 0 until n) {
                        val k = keep(i)
                        // Light spreads like haze; the subject stays sharp in it.
                        fun haze(c: Float, s: Float) = 1 - (1 - sqrt(s) * 1.05f) * (1 - c * 0.35f)
                        val gr = haze(r[i], br[i]) * 1.02f
                        val gg = haze(g[i], bg[i])
                        val gb = haze(b[i], bb[i]) * 1.04f
                        put(i, mix(gr, lift(r[i]) * 1.03f, k), mix(gg, lift(g[i]) * 1.02f, k), mix(gb, lift(b[i]), k))
                    }
                }
                SPOTLIGHT -> {
                    val near = mask?.let { Plane(w, h, it.clone()).blur(unit * 30).v }
                    for (i in 0 until n) {
                        val k = keep(i)
                        val x = (i % w).toFloat() / w - 0.5f
                        val yy = (i / w).toFloat() / h - 0.5f
                        val around = near?.get(i)?.let { 0.25f + 0.75f * smooth(0f, 0.5f, it) } ?: (1 - smooth(0.2f, 0.75f, sqrt(x * x + yy * yy)))
                        val d = mix(0.22f + 0.5f * around, 1.05f, k)
                        put(i, r[i] * d, g[i] * d, b[i] * d * (if (k < 0.5f) 1.04f else 1f))
                    }
                }
            }
        }

        private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
        private fun lift(c: Float) = (c * 1.08f).coerceAtMost(1f)
        private fun poster(c: Float): Float {
            // Four bands with soft steps, so that smooth skin does not break into spots.
            val x = c.coerceIn(0f, 1f) * 4
            val k = kotlin.math.floor(x).coerceAtMost(3f)
            val step = smooth(0.42f, 0.58f, x - k)
            return 0.18f + (k + step) * 0.2f
        }
        private fun wash(c: Float) = 1 - (1 - c.coerceIn(0f, 1f)).pow(1.25f) * 0.92f

        /** A pencil drawing of [y]: the dark parts are lines where the light changes, shaded softly. */
        fun pencil(y: FloatArray, w: Int, h: Int, unit: Int): FloatArray {
            val inv = Plane(w, h, FloatArray(y.size) { 1 - y[it] }).blur(unit * 4).v
            val grain = paper(w, h, unit)
            return FloatArray(y.size) {
                // A colour dodge: what equals its surroundings turns white.
                val d = (y[it] / (1.0001f - inv[it]).coerceAtLeast(0.02f)).coerceAtMost(1f)
                val v = d.pow(2.2f)
                (v * (0.95f + 0.05f * grain[it])).coerceIn(0f, 1f)
            }
        }

        /** How strongly the light changes at each point. */
        fun edges(y: FloatArray, w: Int, h: Int, unit: Int): FloatArray {
            val s = Plane(w, h, y.clone()).blur(unit).v
            val out = FloatArray(y.size)
            val d = unit
            for (j in d until h - d) for (x in d until w - d) {
                val i = j * w + x
                val gx = s[i + d] - s[i - d]
                val gy = s[i + d * w] - s[i - d * w]
                out[i] = sqrt(gx * gx + gy * gy)
            }
            return out
        }

        /** Even, soft paper grain, the same every time. */
        private fun paper(w: Int, h: Int, r: Int): FloatArray {
            var seed = 0x2545F491
            val raw = FloatArray(w * h) {
                seed = seed xor (seed shl 13)
                seed = seed xor (seed ushr 17)
                seed = seed xor (seed shl 5)
                (seed and 0xFFFF) / 65535f
            }
            val p = Plane(w, h, raw).blur(max(1, r / 2)).v
            var lo = 1f
            var hi = 0f
            for (v in p) { lo = min(lo, v); hi = max(hi, v) }
            val span = (hi - lo).coerceAtLeast(1e-4f)
            for (i in p.indices) p[i] = (p[i] - lo) / span
            return p
        }

        @Suppress("unused")
        private fun near(a: Float, b: Float) = abs(a - b) < 1e-6f
    }
}
