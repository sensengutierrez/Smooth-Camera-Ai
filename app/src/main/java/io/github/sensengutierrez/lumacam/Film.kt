package io.github.sensengutierrez.lumacam

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The texture of film over a finished photo: crisper detail, a red glow around small lights (halation), darker corners
 * and grain. It works on bands of rows, so a 12 megapixel photo needs little extra memory.
 */
object Film {
    /** Texture amounts: grain, halation, vignette, detail. */
    class Level(val grain: Float, val halo: Float, val vignette: Float, val detail: Float)

    val LIGHT = Level(0.016f, 0.6f, 0.2f, 0.2f)
    val STRONG = Level(0.03f, 1.0f, 0.34f, 0.35f)
    val NAMES = listOf("Auto", "Off", "Light", "Strong")

    /** 1 light, 2 strong, else nothing. */
    fun level(n: Int) = when (n) { 1 -> LIGHT; 2 -> STRONG; else -> null }

    fun apply(img: Pix, level: Level, seed: Int = 7) {
        val w = img.w
        val h = img.h
        val short = min(w, h).toFloat()
        // What spreads far is worked out on a small copy.
        val small = Bands.shrink(img, 640)
        val sw = small.w
        val sh = small.h
        val ss = min(sw, sh).toFloat()
        val y = FloatArray(sw * sh) { luma(small.px[it]) }
        val big = Plane(sw, sh, y.clone()).blur(max(1, (ss / 40).toInt()))
        val hi = FloatArray(y.size) { ((y[it] - 0.86f) / 0.12f).coerceIn(0f, 1f) }
        val near = Plane(sw, sh, hi.clone()).blur(max(1, (ss / 90).toInt())).v
        val wide = Plane(sw, sh, hi.clone()).blur(max(1, (ss / 14).toInt())).v
        // A glow outside small lights only: big bright walls would get pink edges.
        val ring = Plane(sw, sh, FloatArray(y.size) { (near[it] - hi[it]).coerceIn(0f, 1f) * (1 - 2.5f * wide[it]).coerceIn(0f, 1f) })
        val cell = max(1f, short / 1400f)
        Bands.run(h, 48, { arrayOf(IntArray(w * 50), IntArray(w * 48)) }) { (src, out), y0, rows ->
            val top = max(0, y0 - 1)
            val bottom = min(h, y0 + rows + 1)
            img.read(top, bottom - top, src)
            for (j in 0 until rows) {
                val yy = y0 + j
                val o = (yy - top) * w
                val up = if (yy > 0) o - w else o
                val down = if (yy < h - 1) o + w else o
                for (x in 0 until w) {
                    val p = src[o + x]
                    var r = (p ushr 16 and 255) / 255f
                    var g = (p ushr 8 and 255) / 255f
                    var b = (p and 255) / 255f
                    val l = 0.299f * r + 0.587f * g + 0.114f * b
                    // Detail: local contrast from the small copy, fine edges from the neighbours.
                    val xl = if (x > 0) x - 1 else x
                    val xr = if (x < w - 1) x + 1 else x
                    var around = 0f
                    for (q in intArrayOf(src[up + xl], src[up + x], src[up + xr], src[o + xl], src[o + xr], src[down + xl], src[down + x], src[down + xr])) around += luma(q)
                    val fine = (around + l) / 9f
                    val d = ((l - big.at(x, yy, w, h)) + (l - fine) * 0.8f) * level.detail * (0.5f + 0.5f * (1 - kotlin.math.abs(2 * l - 1)))
                    r += d
                    g += d
                    b += d
                    val glow = level.halo * ring.at(x, yy, w, h)
                    r += glow
                    g += glow * 0.25f
                    b += glow * 0.08f
                    val dist = hypot((x - w / 2f) / (w / 2f), (yy - h / 2f) / (h / 2f)) / 1.414f
                    val v = 1 - level.vignette * ((dist - 0.45f) / 0.6f).coerceIn(0f, 1f).pow(1.6f)
                    r *= v
                    g *= v
                    b *= v
                    val m = ((r + g + b) / 3).coerceIn(0f, 1f)
                    val n = level.grain * grain(x / cell, yy / cell, seed) * (0.25f + 3 * m * (1 - m))
                    out[j * w + x] = rgb((r + n) * 255, (g + n) * 255, (b + n) * 255)
                }
            }
            img.write(y0, rows, out)
        }
    }

    private fun luma(p: Int) = (0.299f * (p ushr 16 and 255) + 0.587f * (p ushr 8 and 255) + 0.114f * (p and 255)) / 255f

    /** Smooth noise with a spread of about 1, the same for the same place. */
    private fun grain(x: Float, y: Float, seed: Int): Float {
        val x0 = kotlin.math.floor(x).toInt()
        val y0 = kotlin.math.floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        fun at(i: Int, j: Int): Float {
            var k = i * 374761393 + j * 668265263 + seed * 144269504
            k = (k xor (k ushr 13)) * 1274126177
            k = k xor (k ushr 16)
            val a = (k and 0xFFFF) / 65535f
            val b = (k ushr 16 and 0xFFFF) / 65535f
            // Two uniform numbers make a softer, more film-like spread.
            return (a + b - 1f) * 2.45f
        }
        val top = at(x0, y0) + (at(x0 + 1, y0) - at(x0, y0)) * fx
        val bottom = at(x0, y0 + 1) + (at(x0 + 1, y0 + 1) - at(x0, y0 + 1)) * fx
        return top + (bottom - top) * fy
    }

    @Suppress("unused")
    private fun spread(v: FloatArray) = sqrt(v.sumOf { (it * it).toDouble() } / v.size)
}
