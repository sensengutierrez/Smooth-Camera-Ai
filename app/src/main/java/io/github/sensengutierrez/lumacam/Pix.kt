package io.github.sensengutierrez.lumacam

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/** Row access to an ARGB image. Bitmaps implement it on the phone and plain arrays in the unit tests. */
interface Pix {
    val w: Int
    val h: Int
    fun read(y: Int, rows: Int, out: IntArray)
    fun write(y: Int, rows: Int, src: IntArray)
}

class ArrayPix(override val w: Int, override val h: Int, val px: IntArray = IntArray(w * h)) : Pix {
    override fun read(y: Int, rows: Int, out: IntArray) = System.arraycopy(px, y * w, out, 0, rows * w)
    override fun write(y: Int, rows: Int, src: IntArray) = System.arraycopy(src, 0, px, y * w, rows * w)
}

/** A small single-channel map, sampled smoothly at full resolution. */
class Plane(val w: Int, val h: Int, val v: FloatArray = FloatArray(w * h)) {
    /** Bilinear value at pixel ([x],[y]) of an image that is [fw] x [fh]. */
    fun at(x: Int, y: Int, fw: Int, fh: Int): Float {
        val sx = ((x + 0.5f) * w / fw - 0.5f).coerceIn(0f, w - 1f)
        val sy = ((y + 0.5f) * h / fh - 0.5f).coerceIn(0f, h - 1f)
        val x0 = sx.toInt()
        val y0 = sy.toInt()
        val x1 = if (x0 + 1 < w) x0 + 1 else x0
        val y1 = if (y0 + 1 < h) y0 + 1 else y0
        val fx = sx - x0
        val fy = sy - y0
        val a = v[y0 * w + x0] + (v[y0 * w + x1] - v[y0 * w + x0]) * fx
        val b = v[y1 * w + x0] + (v[y1 * w + x1] - v[y1 * w + x0]) * fx
        return a + (b - a) * fy
    }

    /** Three box passes, close to a Gaussian. Edges are extended. */
    fun blur(radius: Int): Plane {
        if (radius < 1) return this
        val tmp = FloatArray(v.size)
        repeat(3) {
            box(v, tmp, w, h, radius)
            transposeBox(tmp, v, w, h, radius)
        }
        return this
    }

    private fun box(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int) {
        val k = 1f / (2 * r + 1)
        for (y in 0 until h) {
            val o = y * w
            var sum = 0f
            for (i in -r..r) sum += src[o + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                dst[o + x] = sum * k
                sum += src[o + (x + r + 1).coerceAtMost(w - 1)] - src[o + (x - r).coerceAtLeast(0)]
            }
        }
    }

    private fun transposeBox(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int) {
        val k = 1f / (2 * r + 1)
        val sum = FloatArray(w)
        for (i in -r..r) {
            val o = i.coerceIn(0, h - 1) * w
            for (x in 0 until w) sum[x] += src[o + x]
        }
        for (y in 0 until h) {
            val add = (y + r + 1).coerceAtMost(h - 1) * w
            val sub = (y - r).coerceAtLeast(0) * w
            val o = y * w
            for (x in 0 until w) {
                dst[o + x] = sum[x] * k
                sum[x] += src[add + x] - src[sub + x]
            }
        }
    }
}

fun luma(p: Int) = (0.299f * (p ushr 16 and 255) + 0.587f * (p ushr 8 and 255) + 0.114f * (p and 255)) / 255f
fun smooth(a: Float, b: Float, x: Float): Float {
    val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}
fun rgb(r: Float, g: Float, b: Float) = (255 shl 24) or
    ((r + 0.5f).toInt().coerceIn(0, 255) shl 16) or
    ((g + 0.5f).toInt().coerceIn(0, 255) shl 8) or
    (b + 0.5f).toInt().coerceIn(0, 255)

val TO_LINEAR = FloatArray(256) { val c = it / 255f; if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f) }
fun toSrgb(l: Float): Float {
    val c = l.coerceIn(0f, 1f)
    return if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1 / 2.4f) - 0.055f
}

object Bands {
    /** Runs [work] for bands of rows on all cores. Each worker gets its own state from [state]. */
    fun <S> run(h: Int, band: Int, state: () -> S, work: (S, Int, Int) -> Unit) {
        val n = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val pool = Executors.newFixedThreadPool(n)
        try {
            val next = AtomicInteger(0)
            val tasks = List(n) {
                Callable {
                    val s = state()
                    while (true) {
                        val y = next.getAndAdd(band)
                        if (y >= h) break
                        work(s, y, minOf(band, h - y))
                    }
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdown()
        }
    }

    /** Average-downscales to at most [longest] pixels on the long side. */
    fun shrink(src: Pix, longest: Int): ArrayPix {
        val step = maxOf(1, (maxOf(src.w, src.h) + longest - 1) / longest)
        val w = maxOf(1, src.w / step)
        val h = maxOf(1, src.h / step)
        val out = ArrayPix(w, h)
        run(h, 8, { IntArray(src.w * step) }) { buf, y0, rows ->
            for (y in y0 until y0 + rows) {
                val n = minOf(step, src.h - y * step)
                src.read(y * step, n, buf)
                for (x in 0 until w) {
                    var r = 0
                    var g = 0
                    var b = 0
                    for (j in 0 until n) for (i in 0 until step) {
                        val p = buf[j * src.w + x * step + i]
                        r += p ushr 16 and 255
                        g += p ushr 8 and 255
                        b += p and 255
                    }
                    val k = 1f / (n * step)
                    out.px[y * w + x] = rgb(r * k, g * k, b * k)
                }
            }
        }
        return out
    }
}
