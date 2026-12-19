package io.github.sensengutierrez.lumacam

import kotlin.math.abs
import kotlin.math.pow

/** Product photos: white that is white, and a clean backdrop behind the cut-out subject. */
object Studio {
    class Backdrop(val title: String, val colour: Int?)

    /** The first one keeps the real background, blurred. */
    val BACKDROPS = listOf(
        Backdrop("Blur", null), Backdrop("White", 0xFFFAFAFA.toInt()), Backdrop("Cream", 0xFFF3E9DA.toInt()),
        Backdrop("Blush", 0xFFF2D9D5.toInt()), Backdrop("Sage", 0xFFCFDACB.toInt()),
    )

    /**
     * Gains for red, green and blue that take the colour of the lamps out of a picture. Pale things - petals, paper,
     * walls, stone - show that colour best, the brighter the better. [count] pixels are looked at, from [pixel].
     */
    fun white(count: Int, pixel: (Int) -> Int): FloatArray {
        val sum = DoubleArray(3)
        var all = 0.0
        for (i in 0 until count) {
            val p = pixel(i)
            val r = p ushr 16 and 255
            val g = p ushr 8 and 255
            val b = p and 255
            val mx = maxOf(r, g, b)
            val sat = (mx - minOf(r, g, b)) / (mx + 1f)
            if (mx !in 90..248 || sat > 0.42f) continue
            val k = (mx / 255.0).pow(3) * (1 - sat / 0.42)
            sum[0] += r * k
            sum[1] += g * k
            sum[2] += b * k
            all += k
        }
        if (all < count * 0.01) return floatArrayOf(1f, 1f, 1f)
        val grey = 0.3 * sum[0] + 0.59 * sum[1] + 0.11 * sum[2]
        val gain = FloatArray(3) { (grey / sum[it]).pow(0.8).toFloat().coerceIn(0.75f, 1.4f) }
        // Nothing may get darker for it.
        val k = 1 / (0.3f * gain[0] + 0.59f * gain[1] + 0.11f * gain[2])
        return FloatArray(3) { gain[it] * maxOf(1f, k) }
    }

    fun white(img: Pix): FloatArray = Bands.shrink(img, 240).let { s -> white(s.px.size) { s.px[it] } }

    fun balance(img: Pix, gain: FloatArray) {
        val table = Array(3) { c ->
            IntArray(256) { v ->
                val x = v * gain[c]
                // Bright tones bend towards white instead of being cut off in one channel.
                (if (x <= 215) x else 255 - 40 * kotlin.math.exp((215 - x) / 40f)).toInt().coerceIn(0, 255)
            }
        }
        each(img) { p, _, _ ->
            val r = p ushr 16 and 255
            val g = p ushr 8 and 255
            val b = p and 255
            // What is burnt out is white already and must not turn blue.
            val k = smooth(0.86f, 1f, minOf(r, g, b) / 255f)
            rgb(table[0][r] * (1 - k) + r * k, table[1][g] * (1 - k) + g * k, table[2][b] * (1 - k) + b * k)
        }
    }

    private fun each(img: Pix, f: (Int, Int, Int) -> Int) {
        val w = img.w
        Bands.run(img.h, 32, { IntArray(w * 32) }) { buf, y0, rows ->
            img.read(y0, rows, buf)
            for (i in 0 until rows * w) buf[i] = f(buf[i], i % w, y0 + i / w)
            img.write(y0, rows, buf)
        }
    }

    /**
     * Cuts off pieces of the background that came along with the subject: places near the outline whose colour is common
     * in the surroundings but not in the subject itself.
     */
    fun trim(img: Pix, mask: Plane): Plane {
        val g = Bands.shrink(img, 480)
        val w = g.w
        val h = g.h
        val n = w * h
        val m = Plane(w, h, FloatArray(n) { mask.at(it % w, it / w, w, h) })
        val deep = Plane(w, h, m.v.clone()).blur(w / 28)
        fun bin(p: Int): Int {
            // Shade matters little, tint a lot.
            val l = luma(p)
            val a = (((p ushr 16 and 255) - (p ushr 8 and 255)) / 8 + 16).coerceIn(0, 31)
            val b = (((p ushr 8 and 255) - (p and 255)) / 8 + 16).coerceIn(0, 31)
            return ((l * 7.99f).toInt() * 32 + a) * 32 + b
        }
        val inner = FloatArray(8 * 1024)
        val outer = FloatArray(8 * 1024)
        var ni = 1f
        var no = 1f
        val bins = IntArray(n) { bin(g.px[it]) }
        for (i in 0 until n) {
            if (deep.v[i] > 0.93f) {
                inner[bins[i]]++
                ni++
            } else if (m.v[i] < 0.05f && deep.v[i] > 0.002f) {
                outer[bins[i]]++
                no++
            }
        }
        fun near(t: FloatArray, b: Int): Float {
            var sum = 0f
            for (l in -1..1) for (x in -1..1) for (y in -1..1) {
                val k = b + l * 1024 + x * 32 + y
                if (k in t.indices) sum += t[k] * (if (l == 0) 1f else 0.5f)
            }
            return sum
        }
        // A true outline shows as a step in colour. Where the cut runs through one and the same thing there is none.
        val soft = Array(3) { c -> Plane(w, h, FloatArray(n) { (g.px[it] ushr (16 - 8 * c) and 255) / 255f }).blur(1) }
        val odd = FloatArray(n)
        for (i in 0 until n) if (m.v[i] > 0.3f && deep.v[i] < 0.9f) {
            val o = near(outer, bins[i]) / no
            val s = near(inner, bins[i]) / ni
            if (o > 0.0015f && o > s * 2.5f) odd[i] = 1f
        }
        val calm = Plane(w, h, odd).blur(2)
        // Only whole pieces that are open to the outside, not specks or shadows inside the subject.
        val seen = BooleanArray(n)
        val out = m.v.clone()
        val stack = IntArray(n)
        for (start in 0 until n) {
            if (seen[start] || calm.v[start] < 0.5f || m.v[start] < 0.3f) continue
            var end = 0
            var at = 0
            var open = 0
            var step = 0f
            stack[end++] = start
            seen[start] = true
            while (at < end) {
                val i = stack[at++]
                val x = i % w
                val y = i / w
                fun go(j: Int) {
                    if (m.v[j] < 0.3f) {
                        open++
                        // Colour a little inside against a little outside.
                        val dx = j % w - x
                        val dy = j / w - y
                        fun at(k: Int) = (y + dy * k).coerceIn(0, h - 1) * w + (x + dx * k).coerceIn(0, w - 1)
                        for (c in soft) step += abs(c.v[at(-3)] - c.v[at(5)])
                    } else if (!seen[j] && calm.v[j] >= 0.5f) {
                        seen[j] = true
                        stack[end++] = j
                    }
                }
                if (x > 0) go(i - 1)
                if (x < w - 1) go(i + 1)
                if (y > 0) go(i - w)
                if (y < h - 1) go(i + w)
            }
            if (end > n / 2500 && end < n / 45 && open > kotlin.math.sqrt(end.toFloat()) * 0.7f && step < open * 0.16f) for (k in 0 until end) out[stack[k]] = 0f
        }
        return Plane(w, h, out).blur(1)
    }

    /**
     * The person and nothing else. The finder of things ([found]) draws finer outlines, but now and then it takes the floor for
     * a part of somebody; then, and wherever the [person] finder sees nobody near, it is not believed.
     */
    fun only(found: Plane?, person: Plane): Plane {
        val sure = Masks.clean(person) ?: person
        if (found == null) return sure
        val w = found.w
        val h = found.h
        val body = Plane(w, h, FloatArray(w * h) { sure.at(it % w, it / w, w, h) })
        if (Masks.overlap(found, body) < 0.8f) return body
        val near = Plane(w, h, body.v.clone()).blur(maxOf(1, w / 60))
        return Plane(w, h, FloatArray(w * h) { found.v[it] * smooth(0.02f, 0.16f, near.v[it]) })
    }

    /**
     * As [only], for a person seen from their own hand. The [person] finder knows faces and shoulders better than legs from
     * above, so legs are taken from [found] as long as they are no wider than somebody's body: a floor is.
     */
    fun body(found: Plane?, person: Plane): Plane {
        val sure = Masks.clean(person) ?: person
        if (found == null) return sure
        val w = found.w
        val h = found.h
        val both = Plane(w, h, FloatArray(w * h) { sure.at(it % w, it / w, w, h) })
        val near = Plane(w, h, both.v.clone()).blur(maxOf(1, w / 40))
        val widths = IntArray(h) { y -> (0 until w).count { both.v[y * w + it] > 0.5f } }
        val most = (widths.maxOrNull() ?: 0).coerceAtMost(w * 3 / 4)
        val end = widths.indexOfLast { it > w / 40 }
        for (y in 0 until h) {
            val wide = (0 until w).count { found.v[y * w + it] > 0.5f }
            for (x in 0 until w) {
                val i = y * w + x
                if (wide <= most && y > end - h / 6) both.v[i] = maxOf(both.v[i], found.v[i])
                // Higher up the finer outline counts, where the two agree.
                else if (wide <= most * 1.3f) both.v[i] = found.v[i] * smooth(0.02f, 0.16f, near.v[i])
            }
        }
        return Masks.clean(both) ?: both
    }

    /** Takes out of [cut] what reaches in from the border and is no part of the [person]: a stick, a holder. */
    fun unstick(cut: Plane, person: Plane): Plane {
        val w = cut.w
        val h = cut.h
        val near = Plane(w, h, FloatArray(w * h) { person.at(it % w, it / w, w, h) }).blur(maxOf(1, w / 90))
        val odd = BooleanArray(w * h) { cut.v[it] > 0.15f && near.v[it] < 0.22f }
        val out = cut.v.clone()
        val stack = IntArray(w * h)
        val seen = BooleanArray(w * h)
        for (s in odd.indices) {
            if (!odd[s] || seen[s]) continue
            var end = 0
            var edge = false
            var top = h
            var bottom = 0
            var i = 0
            stack[end++] = s
            seen[s] = true
            while (i < end) {
                val q = stack[i++]
                val x = q % w
                val y = q / w
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
                if (x == 0 || x == w - 1 || y == h - 1) edge = true
                for (n in intArrayOf(if (x > 0) q - 1 else -1, if (x < w - 1) q + 1 else -1, if (y > 0) q - w else -1, if (y < h - 1) q + w else -1)) {
                    if (n < 0 || seen[n] || !odd[n]) continue
                    seen[n] = true
                    stack[end++] = n
                }
            }
            // Something broad is more likely a coat or legs that the person finder missed.
            if (edge && end / (bottom - top + 1f) < 0.2f * w) for (k in 0 until end) out[stack[k]] = 0f
        }
        return Plane(w, h, out)
    }

    /** The subject alone on a clear ground, cut to its size, with clean colours at the rim. Null when there is nothing. */
    fun sticker(img: ArrayPix, mask: Plane, at: IntArray? = null): ArrayPix? {
        val w = img.w
        val h = img.h
        val cut = Portrait.Cut(img, mask)
        val alpha = Plane(w, h, FloatArray(w * h) { cut.at(it % w, it / w, w, h, img.px[it]) })
        var x0 = w
        var y0 = h
        var x1 = -1
        var y1 = -1
        for (i in alpha.v.indices) if (alpha.v[i] > 0.3f) {
            x0 = minOf(x0, i % w)
            x1 = maxOf(x1, i % w)
            y0 = minOf(y0, i / w)
            y1 = maxOf(y1, i / w)
        }
        if (x1 - x0 < 8 || y1 - y0 < 8) return null
        at?.let { it[0] = x0; it[1] = y0 }
        val sure = Plane(w, h, FloatArray(w * h) { smooth(0.9f, 1f, alpha.v[it]) + 1e-5f })
        val own = Array(3) { c -> Plane(w, h, FloatArray(w * h) { (img.px[it] ushr (16 - 8 * c) and 255) * sure.v[it] }) }
        val r = maxOf(1, w / 260)
        sure.blur(r)
        for (p in own) p.blur(r)
        val out = ArrayPix(x1 - x0 + 1, y1 - y0 + 1)
        for (y in 0 until out.h) for (x in 0 until out.w) {
            val i = (y + y0) * w + x + x0
            val a = alpha.v[i]
            val k = 1 - smooth(0.85f, 1f, a)
            fun mix(s: Int, c: Int): Float {
                val v = (img.px[i] ushr s and 255).toFloat()
                return v + (own[c].v[i] / sure.v[i] - v) * k
            }
            out.px[y * out.w + x] = (rgb(mix(16, 0), mix(8, 1), mix(0, 2)) and 0xFFFFFF) or ((a * 255 + 0.5f).toInt() shl 24)
        }
        return out
    }

    /**
     * Small gaps inside the subject that the AI left open (a clear lid, a tape roll, a gap in a ribbon) are taken as part
     * of it: a hole in a product looks far worse than a little of the real background showing through it.
     */
    fun fillHoles(mask: Plane, most: Float = 0.015f): Plane {
        val w = mask.w
        val h = mask.h
        val n = w * h
        val out = mask.v.clone()
        val seen = BooleanArray(n)
        val stack = IntArray(n)
        for (s in 0 until n) {
            if (seen[s] || mask.v[s] >= 0.5f) continue
            var end = 0
            var at = 0
            var open = false
            stack[end++] = s
            seen[s] = true
            while (at < end) {
                val i = stack[at++]
                val x = i % w
                val y = i / w
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) open = true
                for (j in intArrayOf(if (x > 0) i - 1 else -1, if (x < w - 1) i + 1 else -1, if (y > 0) i - w else -1, if (y < h - 1) i + w else -1)) {
                    if (j < 0 || seen[j] || mask.v[j] >= 0.5f) continue
                    seen[j] = true
                    stack[end++] = j
                }
            }
            if (!open && end < n * most) for (k in 0 until end) out[stack[k]] = 1f
        }
        return Plane(w, h, out)
    }

    /**
     * Puts the subject in front of [colour] as in a studio: the backdrop is lit a little brighter behind the subject and
     * falls off softly to the corners, and the subject casts a shadow on the ground under it only, not a halo all round.
     */
    fun place(img: Pix, cut: Portrait.Cut, colour: Int) {
        val low = Bands.shrink(img, 900)
        val lw = low.w
        val lh = low.h
        val alpha = Plane(lw, lh, FloatArray(lw * lh) { cut.at(it % lw, it / lw, lw, lh, low.px[it]) })
        // The subject's own colours carried outwards over its rim: there the photo is mixed with the old background.
        val sure = Plane(lw, lh, FloatArray(lw * lh) { smooth(0.9f, 1f, alpha.v[it]) + 1e-5f })
        val own = Array(3) { c -> Plane(lw, lh, FloatArray(lw * lh) { (low.px[it] ushr (16 - 8 * c) and 255) * sure.v[it] }) }
        val r = maxOf(1, lw / 260)
        sure.blur(r)
        for (p in own) {
            p.blur(r)
            for (i in p.v.indices) p.v[i] /= sure.v[i]
        }
        // Where the subject stands: its lowest rows, column by column.
        var top = lh
        var bottom = -1
        var left = lw
        var right = -1
        for (i in alpha.v.indices) if (alpha.v[i] > 0.5f) {
            top = minOf(top, i / lw)
            bottom = maxOf(bottom, i / lw)
            left = minOf(left, i % lw)
            right = maxOf(right, i % lw)
        }
        val foot = FloatArray(lw * lh)
        if (bottom >= 0) {
            val tall = (bottom - top + 1).toFloat()
            for (x in 0 until lw) {
                var low0 = -1
                for (y in bottom downTo maxOf(top, bottom - (tall * 0.25f).toInt())) if (alpha.v[y * lw + x] > 0.5f) { low0 = y; break }
                if (low0 < 0) continue
                // A dark line where it touches the ground and a soft fall-off in front of it.
                for (y in low0 until minOf(lh, low0 + (tall * 0.12f).toInt() + 2)) {
                    val d = (y - low0) / (tall * 0.12f + 1)
                    foot[y * lw + x] = maxOf(foot[y * lw + x], (1 - d) * (1 - d))
                }
            }
        }
        val touch = Plane(lw, lh, foot.clone()).blur(maxOf(1, lw / 260))
        val soft = Plane(lw, lh, foot).blur(maxOf(1, lw / 40))
        val cx = if (right >= 0) (left + right) / 2f / lw else 0.5f
        val cy = if (bottom >= 0) (top + bottom) / 2f / lh else 0.5f
        val w = img.w
        val h = img.h
        each(img) { p, x, y ->
            val a = cut.at(x, y, w, h, p)
            if (a >= 0.998f) return@each p
            // Light: brightest a little above the subject's middle, softly darker towards the corners.
            val dx = x / w.toFloat() - cx
            val dy = y / h.toFloat() - (cy - 0.08f)
            val light = 1.05f - 0.08f * kotlin.math.min(1f, (dx * dx * 1.4f + dy * dy) * 1.6f)
            val shade = light * (1 - 0.30f * touch.at(x, y, w, h) - 0.18f * soft.at(x, y, w, h))
            val rim = 1 - smooth(0.85f, 1f, a)
            // A little noise, or the soft shading would show as lines between one step of brightness and the next.
            var z = x * 374761393 + y * 668265263
            z = (z xor (z ushr 13)) * 1274126177
            val grain = (((z xor (z ushr 16)) and 1023) / 1023f - 0.5f) * 1.6f
            fun mix(s: Int, c: Int): Float {
                val v = (p ushr s and 255).toFloat()
                return (v + (own[c].at(x, y, w, h) - v) * rim) * a + ((colour ushr s and 255) * shade + grain) * (1 - a)
            }
            rgb(mix(16, 0), mix(8, 1), mix(0, 2))
        }
    }
}
