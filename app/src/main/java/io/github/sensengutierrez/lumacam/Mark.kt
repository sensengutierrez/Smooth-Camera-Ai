package io.github.sensengutierrez.lumacam

import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Proof of origin that cannot be seen.
 *
 * In photos it is a very faint pattern spread over the whole picture. Its signs come from a passcode, so nobody without
 * the passcode can show or fake it, and it sits in broad waves, so smaller copies and stronger JPEG compression keep it.
 * In .cube files it is the last decimal of every number.
 */
object Mark {
    private const val CELLS = 96
    /** Every LumaCam photo carries this one; it only says which app took the picture. */
    const val APP = "LumaCam photo"

    /** How far a match must stand out from chance, in standard deviations. */
    const val SURE = 7f

    private fun bits(code: String, n: Int): BooleanArray {
        val out = BooleanArray(n)
        val sha = MessageDigest.getInstance("SHA-256")
        var block = ByteArray(0)
        for (i in 0 until n) {
            if (i % 256 == 0) block = sha.digest("$code|${i / 256}".toByteArray())
            out[i] = block[i % 256 / 8].toInt() shr (i % 8) and 1 == 1
        }
        return out
    }

    /** Weaves the patterns of [codes] into [pix]. */
    fun embed(pix: Pix, codes: List<String>) {
        if (codes.isEmpty() || pix.w < CELLS * 4 || pix.h < CELLS * 4) return
        val signs = codes.map { bits(it, CELLS * CELLS) }
        val each = if (codes.size == 1) 0.5f else 0.36f
        val w = pix.w
        val h = pix.h
        val busy = activity(pix)
        // Strength and sign of the pattern in every cell.
        val sum = FloatArray(CELLS * CELLS) { i ->
            val a = each + 0.09f * minOf(busy[i], 14f)
            signs.count { it[i] }.let { 2 * it - signs.size } * a
        }
        val cellX = IntArray(w) { (it.toLong() * CELLS / w).toInt() }
        val waveX = FloatArray(w) { sin(2 * PI * ((it + 0.5) * CELLS / w)).toFloat() }
        Bands.run(h, 32, { IntArray(w * 32) }) { buf, y0, rows ->
            pix.read(y0, rows, buf)
            for (j in 0 until rows) {
                val y = y0 + j
                val row = (y.toLong() * CELLS / h).toInt() * CELLS
                val wy = sin(2 * PI * ((y + 0.5) * CELLS / h)).toFloat()
                var noise = y * 1103515245 + 12345
                for (x in 0 until w) {
                    val i = j * w + x
                    val p = buf[i]
                    // Random rounding keeps fractions of a brightness step, which plain rounding would drop.
                    noise = noise * 1664525 + 1013904223
                    val add = sum[row + cellX[x]] * wy * waveX[x] + (noise ushr 16) / 65536f
                    val d = if (add >= 0) add.toInt() else add.toInt() - 1
                    if (d != 0) buf[i] = (p and -0x1000000) or
                        (((p ushr 16 and 255) + d).coerceIn(0, 255) shl 16) or
                        (((p ushr 8 and 255) + d).coerceIn(0, 255) shl 8) or
                        ((p and 255) + d).coerceIn(0, 255)
                }
            }
            pix.write(y0, rows, buf)
        }
    }

    /** How lively the picture is in each cell; lively places hide more. */
    private fun activity(pix: Pix): FloatArray {
        val s = Bands.shrink(pix, 768)
        val sum = FloatArray(CELLS * CELLS)
        val n = IntArray(CELLS * CELLS)
        for (y in 0 until s.h - 1) for (x in 0 until s.w - 1) {
            val l = luma(s.px[y * s.w + x]) * 255
            val d = abs(l - luma(s.px[y * s.w + x + 1]) * 255) + abs(l - luma(s.px[(y + 1) * s.w + x]) * 255)
            val c = y * CELLS / s.h * CELLS + x * CELLS / s.w
            sum[c] += d
            n[c]++
        }
        return FloatArray(sum.size) { if (n[it] == 0) 0f else sum[it] / n[it] }
    }

    /**
     * How clearly [pix] carries the pattern of [code], in standard deviations. Copies that were turned, or cut in the
     * middle to another common shape, are recognised too.
     */
    fun find(pix: ArrayPix, code: String): Float {
        val signs = bits(code, CELLS * CELLS)
        var best = 0f
        var img = pix
        repeat(4) { turn ->
            if (turn > 0) img = quarter(img)
            val shape = img.w.toFloat() / img.h
            val lum = FloatArray(img.px.size) { luma(img.px[it]) * 255 }
            best = maxOf(best, match(lum, img.w, img.h, 1f, 1f, signs))
            if (best < SURE) for (was in SHAPES) {
                if (abs(was / shape - 1) < 0.02f) continue
                best = maxOf(best, if (was > shape) match(lum, img.w, img.h, shape / was, 1f, signs) else match(lum, img.w, img.h, 1f, was / shape, signs))
            }
            if (best >= SURE) return best
        }
        return best
    }

    private val SHAPES = listOf(3 / 4f, 4 / 3f, 9 / 16f, 16 / 9f, 1f)

    /** [partX] and [partY]: how much of the original picture this one still shows, around its middle. */
    private fun match(lum: FloatArray, w: Int, h: Int, partX: Float, partY: Float, signs: BooleanArray): Float {
        val sum = FloatArray(CELLS * CELLS)
        val power = FloatArray(CELLS * CELLS)
        val u = FloatArray(w) { (0.5f + ((it + 0.5f) / w - 0.5f) * partX) * CELLS }
        val wave = FloatArray(w) { sin(2 * PI * u[it]).toFloat() }
        for (y in 0 until h) {
            val v = (0.5f + ((y + 0.5f) / h - 0.5f) * partY) * CELLS
            val wy = sin(2 * PI * v).toFloat()
            val row = v.toInt().coerceIn(0, CELLS - 1) * CELLS
            for (x in 0 until w) {
                val k = wave[x] * wy
                val c = row + u[x].toInt().coerceIn(0, CELLS - 1)
                sum[c] += lum[y * w + x] * k
                power[c] += k * k
            }
        }
        // Strong edges would drown the pattern, so no cell gets more than a small say.
        var total = 0.0
        var spread = 0.0
        for (i in sum.indices) if (power[i] > 4f) {
            val c = (sum[i] / power[i]).coerceIn(-2.5f, 2.5f)
            total += if (signs[i]) c else -c
            spread += c * c
        }
        return if (spread < 1e-3) 0f else (total / sqrt(spread)).toFloat()
    }

    private fun quarter(p: ArrayPix): ArrayPix {
        val out = ArrayPix(p.h, p.w)
        for (y in 0 until p.h) for (x in 0 until p.w) out.px[x * out.w + (p.h - 1 - y)] = p.px[y * p.w + x]
        return out
    }

    /** Share of numbers in a .cube file whose last decimal fits [code]: about 0.5 by chance, 1 for our own files. */
    fun cube(text: Sequence<String>, code: String): Float {
        val digits = ArrayList<Boolean>()
        for (line in text) {
            val t = line.trim()
            if (t.isEmpty() || !(t[0].isDigit() || t[0] == '-' || t[0] == '.')) continue
            for (n in t.split(' ', '\t')) if (n.isNotEmpty()) {
                val part = n.substringAfter('.', "")
                if (part.length >= 6) digits += (part[5] - '0') and 1 == 1
                else return 0f
            }
        }
        if (digits.size < 1000) return 0f
        val want = bits("cube|$code", digits.size)
        return digits.indices.count { digits[it] == want[it] }.toFloat() / digits.size
    }
}
