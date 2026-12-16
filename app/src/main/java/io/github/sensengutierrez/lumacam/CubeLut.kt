package io.github.sensengutierrez.lumacam

import java.io.IOException
import java.io.InputStream
import java.util.StringTokenizer

/** A 3D colour lookup table. [data] is RGB floats with red changing fastest, as in the .cube format. */
class CubeLut(
    val title: String?,
    val size: Int,
    val data: FloatArray,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
) {
    /** Applies the LUT in place to ARGB pixels, blended with the original by [strength] (0..1). */
    fun apply(px: IntArray, from: Int, to: Int, strength: Float) {
        val n = size
        // Per-channel tables: lower grid index and the fraction towards the next one.
        val lo = Array(3) { IntArray(256) }
        val fr = Array(3) { FloatArray(256) }
        for (c in 0..2) {
            val span = domainMax[c] - domainMin[c]
            for (v in 0..255) {
                val p = ((v / 255f - domainMin[c]) / span).coerceIn(0f, 1f) * (n - 1)
                val i = p.toInt().coerceAtMost(n - 2)
                lo[c][v] = i
                fr[c][v] = p - i
            }
        }
        val rowStep = n * 3
        val sliceStep = n * n * 3
        for (k in from until to) {
            val p = px[k]
            val r = p ushr 16 and 255
            val g = p ushr 8 and 255
            val b = p and 255
            val base = lo[0][r] * 3 + lo[1][g] * rowStep + lo[2][b] * sliceStep
            val fx = fr[0][r]
            val fy = fr[1][g]
            val fz = fr[2][b]
            var out = p and 0xFF000000.toInt()
            for (c in 0..2) {
                val o = base + c
                val x00 = mix(data[o], data[o + 3], fx)
                val x10 = mix(data[o + rowStep], data[o + rowStep + 3], fx)
                val x01 = mix(data[o + sliceStep], data[o + sliceStep + 3], fx)
                val x11 = mix(data[o + sliceStep + rowStep], data[o + sliceStep + rowStep + 3], fx)
                val v = mix(mix(x00, x10, fy), mix(x01, x11, fy), fz).coerceIn(0f, 1f) * 255f
                val shift = 16 - 8 * c
                val src = (p ushr shift and 255).toFloat()
                out = out or ((mix(src, v, strength) + 0.5f).toInt().coerceIn(0, 255) shl shift)
            }
            px[k] = out
        }
    }

    companion object {
        private const val MAX_SIZE = 65

        private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

        @Throws(IOException::class)
        fun parse(input: InputStream): CubeLut {
            var title: String? = null
            var size = 0
            var data = FloatArray(0)
            var count = 0
            var min = floatArrayOf(0f, 0f, 0f)
            var max = floatArrayOf(1f, 1f, 1f)
            input.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim().removePrefix("﻿")
                    if (line.isEmpty() || line[0] == '#') continue
                    if (line[0].isLetter()) {
                        val parts = line.split(Regex("\\s+"), 2)
                        val rest = parts.getOrElse(1) { "" }.trim()
                        when (parts[0].uppercase()) {
                            "TITLE" -> title = rest.trim('"').trim().ifEmpty { null }
                            "LUT_3D_SIZE" -> {
                                size = rest.toIntOrNull() ?: 0
                                if (size !in 2..MAX_SIZE) throw IOException("Unsupported LUT size: $rest")
                                data = FloatArray(size * size * size * 3)
                            }
                            "LUT_1D_SIZE" -> throw IOException("1D LUTs are not supported, use a 3D .cube")
                            "DOMAIN_MIN" -> min = triple(rest)
                            "DOMAIN_MAX" -> max = triple(rest)
                            "LUT_3D_INPUT_RANGE" -> {
                                val v = rest.split(Regex("\\s+")).mapNotNull { it.toFloatOrNull() }
                                if (v.size != 2) throw IOException("Bad input range")
                                min = FloatArray(3) { v[0] }
                                max = FloatArray(3) { v[1] }
                            }
                        }
                        continue
                    }
                    if (size == 0) throw IOException("Not a 3D .cube LUT")
                    val v = triple(line)
                    if (count + 3 > data.size) throw IOException("Too many LUT entries")
                    v.copyInto(data, count)
                    count += 3
                }
            }
            if (size == 0) throw IOException("Not a 3D .cube LUT")
            if (count != data.size) throw IOException("Incomplete LUT: ${count / 3} of ${data.size / 3} entries")
            for (c in 0..2) if (max[c] <= min[c]) throw IOException("Bad LUT domain")
            return CubeLut(title, size, data, min, max)
        }

        private fun triple(s: String): FloatArray {
            // Called tens of thousands of times per file, so no regular expressions here.
            val t = StringTokenizer(s)
            if (t.countTokens() != 3) throw IOException("Bad LUT row")
            return FloatArray(3) {
                val f = try {
                    t.nextToken().toFloat()
                } catch (e: NumberFormatException) {
                    throw IOException("Bad number in LUT")
                }
                if (!f.isFinite()) throw IOException("Bad number in LUT")
                f
            }
        }
    }
}
