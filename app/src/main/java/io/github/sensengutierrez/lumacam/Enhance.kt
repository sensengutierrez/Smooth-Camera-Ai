package io.github.sensengutierrez.lumacam

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/** What the on-device AI saw in the photo; it decides how strongly each correction is applied. */
enum class Scene(val title: String) {
    PEOPLE("People"), FOOD("Food"), NATURE("Nature"), NIGHT("Low light"), TEXT("Document"), GENERAL("Auto")
}

object Enhance {
    class Amounts(
        val vivid: Float, val clarity: Float, val sharpen: Float, val denoise: Float, val shadows: Float,
        val warmth: Float = 0f, val face: Float = 0.5f,
    )

    /**
     * The look of recent iPhones: bright and natural, soft highlights, little sharpening, and light, even skin.
     * [clarity] (0..1) sets the detail; it leaves skin alone.
     */
    fun phoneStyle(clarity: Float) = Amounts(
        vivid = 0.10f, clarity = 0.20f * clarity, sharpen = 0.05f + 0.75f * clarity,
        denoise = 0.5f - 0.25f * clarity, shadows = 0.55f, warmth = 0f, face = 1f,
    )

    private fun recipe(s: Scene) = when (s) {
        Scene.PEOPLE -> Amounts(vivid = 0.10f, clarity = 0.10f, sharpen = 0.35f, denoise = 0.35f, shadows = 0.35f)
        Scene.FOOD -> Amounts(0.28f, 0.22f, 0.55f, 0.15f, 0.30f)
        Scene.NATURE -> Amounts(0.32f, 0.35f, 0.65f, 0.10f, 0.30f)
        Scene.NIGHT -> Amounts(0.12f, 0.12f, 0.25f, 0.85f, 0.55f)
        Scene.TEXT -> Amounts(-0.10f, 0.30f, 0.90f, 0.20f, 0.10f)
        Scene.GENERAL -> Amounts(0.16f, 0.22f, 0.50f, 0.25f, 0.30f)
    }

    fun isDark(small: ArrayPix): Boolean = small.px.sumOf { luma(it).toDouble() } / small.px.size < 0.2

    /** Corrects [src] into [dst]. [person], when known, keeps skin soft while the rest is sharpened. */
    fun apply(src: Pix, dst: Pix, scene: Scene, person: Plane?, amounts: Amounts? = null) {
        val r = amounts ?: recipe(scene)
        val small = Bands.shrink(src, 480)
        val n = small.px.size
        val lum = FloatArray(n) { luma(small.px[it]) }
        val sorted = lum.sortedArray()
        val lo = sorted[(n * 0.004f).toInt()].coerceAtMost(0.12f)
        val hi = sorted[(n * 0.996f).toInt()].coerceAtLeast(0.72f)
        val span = hi - lo
        val median = ((sorted[n / 2] - lo) / span).coerceIn(0.02f, 0.98f)
        val target = if (scene == Scene.NIGHT) 0.34f else if (amounts != null) 0.56f else 0.48f
        // Move the middle tone only part of the way: a dark mood should stay a mood.
        val gamma = (ln(median + (target - median) * 0.55f) / ln(median))
            .coerceIn(0.6f, if (amounts == null) 1.1f else 0.97f)

        // Gentle white balance from the near-grey parts of the picture.
        val sum = FloatArray(3)
        var cnt = 0
        for (p in small.px) {
            val a = p ushr 16 and 255
            val b = p ushr 8 and 255
            val c = p and 255
            val mx = maxOf(a, b, c)
            if (mx in 50..240 && mx - minOf(a, b, c) < mx * 0.25f) {
                sum[0] += a
                sum[1] += b
                sum[2] += c
                cnt++
            }
        }
        val wb = FloatArray(3) { 1f }
        if (cnt > n / 25) {
            val mean = (sum[0] + sum[1] + sum[2]) / 3
            for (i in 0..2) wb[i] = (mean / sum[i]).pow(0.45f).coerceIn(0.9f, 1.1f)
        }
        val bright = Plane(small.w, small.h, FloatArray(n) { ((lum[it] - lo) / span).coerceIn(0f, 1f) })
        // The surroundings follow edges, which keeps bright rims (halos) from forming around dark things.
        val local = EdgeMask.fit(bright, EdgeMask.lumaOf(small), maxOf(2, small.w / 40), 0.012f)
        // Where skin is, as a soft area: judging each pixel alone would leave blotches.
        val skinArea = Plane(small.w, small.h, FloatArray(n) { skin(small.px[it]) }).blur(maxOf(1, small.w / 120))
        wb[0] *= 1 + r.warmth
        wb[2] *= 1 - r.warmth

        val tone = FloatArray(1024) { (it / 1023f).pow(gamma) }
        val w = src.w
        val h = src.h
        val band = 32
        val sigma = 10f + 16f * r.denoise
        val near = FloatArray(256) { exp(-(it * it) / (2 * sigma * sigma)) }
        class S { val px = IntArray(w * (band + 2)); val out = IntArray(w * band) }
        Bands.run(h, band, { S() }) { s, y0, rows ->
            val top = maxOf(0, y0 - 1)
            val bottom = minOf(h, y0 + rows + 1)
            src.read(top, bottom - top, s.px)
            for (j in 0 until rows) for (x in 0 until w) {
                val y = y0 + j
                val face = skinArea.at(x, y, w, h) * (0.35f + 0.65f * skin(s.px[(y - top) * w + x])) * r.face
                val o = (y - top) * w + x
                val p = s.px[o]
                var cr = (p ushr 16 and 255).toFloat()
                var cg = (p ushr 8 and 255).toFloat()
                var cb = (p and 255).toFloat()
                if (x > 0 && x < w - 1 && y > 0 && y < h - 1) {
                    // Edge-preserving 3x3: similar neighbours average away noise, differing ones are detail.
                    val pg = (p ushr 8 and 255)
                    var wr = 1f
                    var ar = cr
                    var ag = cg
                    var ab = cb
                    var mr = 0f
                    for (k in NEIGHBOURS.indices step 2) {
                        val q = s.px[o + NEIGHBOURS[k + 1] * w + NEIGHBOURS[k]]
                        val qr = (q ushr 16 and 255)
                        val qg = (q ushr 8 and 255)
                        val qb = (q and 255)
                        val k2 = near[abs(qg - pg)]
                        ar += qr * k2
                        ag += qg * k2
                        ab += qb * k2
                        wr += k2
                        mr += 0.3f * qr + 0.59f * qg + 0.11f * qb
                    }
                    val dn = r.denoise
                    val l0 = 0.3f * cr + 0.59f * cg + 0.11f * cb
                    cr += (ar / wr - cr) * dn
                    cg += (ag / wr - cg) * dn
                    cb += (ab / wr - cb) * dn
                    val skin = if (person == null) 0f else person.at(x, y, w, h)
                    val detail = (l0 - mr / 8f).coerceIn(-24f, 24f)
                    // Ignore differences small enough to be noise.
                    val core = detail * smooth(1.5f, 6f, abs(detail))
                    val add = core * r.sharpen * (1 - 0.65f * skin) * (1 - 0.75f * face)
                    cr += add
                    cg += add
                    cb += add
                }
                cr = ((cr / 255f - lo) / span * wb[0]).coerceIn(0f, 1f)
                cg = ((cg / 255f - lo) / span * wb[1]).coerceIn(0f, 1f)
                cb = ((cb / 255f - lo) / span * wb[2]).coerceIn(0f, 1f)
                val l = 0.299f * cr + 0.587f * cg + 0.114f * cb
                val around = local.at(x, y, w, h, luma(p))
                var t = tone[(l * 1023).toInt()]
                // Lift areas that are dark as a whole, then add contrast against the surroundings.
                t += r.shadows * (1 - smooth(0.05f, 0.45f, around)) * t * (1 - t) * 1.2f
                t += r.clarity * (l - around) * (4 * t * (1 - t))
                // Faces get light rather than contrast.
                t += face * (0.20f * t * (1 - t) - 0.6f * r.clarity * (l - around) * (4 * t * (1 - t)))
                val gain = t.coerceIn(0f, 1f) / maxOf(l, 0.004f)
                cr *= gain
                cg *= gain
                cb *= gain
                val mx = maxOf(cr, cg, cb)
                val mn = minOf(cr, cg, cb)
                val sat = if (mx > 0f) (mx - mn) / mx else 0f
                // Vibrance: muted colours gain more than strong ones.
                var k = 1 + r.vivid * (1 - sat)
                // Darkening the black point and lifting contrast redden skin, so skin keeps the colour it came with.
                val skin = skin(p)
                if (skin > 0f && sat > 0.01f) {
                    val top0 = maxOf(p ushr 16 and 255, p ushr 8 and 255, p and 255)
                    val low0 = minOf(p ushr 16 and 255, p ushr 8 and 255, p and 255)
                    val was = (top0 - low0) / top0.coerceAtLeast(1).toFloat()
                    k += (minOf(k, was / sat) * (0.97f - 0.17f * face) - k) * skin
                }
                // Strong colours are already strong enough once they are brighter.
                if (amounts != null) k -= 0.16f * smooth(0.6f, 0.9f, sat)
                // Towards the neutral, slightly golden side: red skin looks sunburnt.
                cg += (cr - cg) * 0.11f * face
                cb += (cr - cb) * 0.03f * face
                val nl = 0.299f * cr + 0.587f * cg + 0.114f * cb
                s.out[j * w + x] = rgb(
                    (nl + (cr - nl) * k) * 255, (nl + (cg - nl) * k) * 255, (nl + (cb - nl) * k) * 255,
                )
            }
            dst.write(y0, rows, s.out)
        }
    }

    /** 0..1: how much a pixel has the hue that skin of any shade shares. */
    fun skin(p: Int): Float {
        val r = (p ushr 16 and 255).toFloat()
        val g = (p ushr 8 and 255).toFloat()
        val b = (p and 255).toFloat()
        if (r <= g || r <= b || r < 35f) return 0f
        val sat = (r - minOf(g, b)) / r
        val hue = (g - b) / (r - minOf(g, b)) * 60f
        return smooth(-20f, -8f, hue) * (1 - smooth(34f, 46f, hue)) * smooth(0.10f, 0.2f, sat) * (1 - smooth(0.72f, 0.85f, sat))
    }

    private val NEIGHBOURS = intArrayOf(-1, -1, 0, -1, 1, -1, -1, 0, 1, 0, -1, 1, 0, 1, 1, 1)
}
