package io.github.sensengutierrez.lumacam

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Brings back what the small 0.5x camera loses: its pictures come out hazy (grey blacks, dull whites), soft and pale.
 * Sets the black and white points from the picture itself, adds local contrast and edge detail (not noise), and a
 * little colour. Works on bands of rows.
 */
object Crisp {
    fun apply(img: Pix, amount: Float = 1f) {
        val w = img.w
        val h = img.h
        val small = Bands.shrink(img, 720)
        val sw = small.w
        val sh = small.h
        val y = FloatArray(sw * sh) { luma(small.px[it]) }
        val tint = neutral(small, amount)
        val sorted = y.sortedArray()
        val black = sorted[(sorted.size * 0.004f).toInt()].coerceIn(0f, 0.12f) * amount
        val white = (1 - (1 - sorted[(sorted.size * 0.997f).toInt().coerceAtMost(sorted.size - 1)]) * amount).coerceIn(0.74f, 1f)
        val span = max(0.5f, white - black)
        val big = Plane(sw, sh, y).blur(max(2, min(sw, sh) / 50))
        val clarity = 0.32f * amount
        val sharp = 1.1f * amount
        Bands.run(h, 48, { arrayOf(IntArray(w * 52), IntArray(w * 48)) }) { (src, out), y0, rows ->
            val top = max(0, y0 - 2)
            val bottom = min(h, y0 + rows + 2)
            img.read(top, bottom - top, src)
            val lum = FloatArray((bottom - top) * w) { luma(src[it]) }
            for (j in 0 until rows) {
                val yy = y0 + j
                val row = yy - top
                for (x in 0 until w) {
                    val p = src[row * w + x]
                    val l = lum[row * w + x]
                    // A 5 x 5 average for edge detail.
                    var sum = 0f
                    var n = 0
                    for (dy in -2..2) {
                        val r = (row + dy).coerceIn(0, bottom - top - 1)
                        for (dx in -2..2) {
                            sum += lum[r * w + (x + dx).coerceIn(0, w - 1)]
                            n++
                        }
                    }
                    var edge = l - sum / n
                    // The faintest wiggles are noise: they are left alone.
                    edge = if (abs(edge) < 0.01f) 0f else edge - 0.01f * Math.signum(edge)
                    val mid = 1 - abs(2 * l - 1)
                    // Both are kept small at strong edges, or they leave a light and dark line round things.
                    val e = edge * sharp * (0.4f + 0.6f * mid)
                    val c0 = (l - big.at(x, yy, w, h)) * clarity * mid
                    val d = e / (1 + abs(e) / 0.035f) + c0 / (1 + abs(c0) / 0.04f)
                    var r = (p ushr 16 and 255) / 255f * tint[0] + d
                    var g = (p ushr 8 and 255) / 255f * tint[1] + d
                    var b = (p and 255) / 255f * tint[2] + d
                    r = (r - black) / span
                    g = (g - black) / span
                    b = (b - black) / span
                    // A little more colour, most where there is little.
                    val m = (r + g + b) / 3
                    val s = (max(r, max(g, b)) - min(r, min(g, b))).coerceIn(0f, 1f)
                    val more = 1 + 0.1f * amount * (1 - s)
                    out[j * w + x] = rgb((m + (r - m) * more) * 255, (m + (g - m) * more) * 255, (m + (b - m) * more) * 255)
                }
            }
            img.write(y0, rows, out)
        }
    }

    /**
     * The small camera's white balance often leaves a cast (green, or blue) over everything. Things that are nearly grey
     * (walls, paper, floors) show it: they are brought back to grey, within limits, so real colours stay.
     */
    fun neutral(img: ArrayPix, amount: Float = 1f): FloatArray {
        var r = 0.0
        var g = 0.0
        var b = 0.0
        var n = 0
        for (p in img.px) {
            val pr = (p ushr 16 and 255) / 255f
            val pg = (p ushr 8 and 255) / 255f
            val pb = (p and 255) / 255f
            val l = (pr + pg + pb) / 3
            if (l < 0.2f || l > 0.97f) continue
            if ((max(pr, max(pg, pb)) - min(pr, min(pg, pb))) / l > 0.28f) continue
            r += pr
            g += pg
            b += pb
            n++
        }
        if (n < img.px.size / 25) return floatArrayOf(1f, 1f, 1f)
        val m = (r + g + b) / 3
        fun gain(c: Double) = (1 + ((m / c).toFloat() - 1) * 0.8f * amount).coerceIn(0.84f, 1.2f)
        val k = floatArrayOf(gain(r), gain(g), gain(b))
        // Brightness stays: only the colour is put right.
        val even = 0.299f * k[0] + 0.587f * k[1] + 0.114f * k[2]
        return FloatArray(3) { k[it] / even }
    }

    private fun luma(p: Int) = (0.299f * (p ushr 16 and 255) + 0.587f * (p ushr 8 and 255) + 0.114f * (p and 255)) / 255f
}
