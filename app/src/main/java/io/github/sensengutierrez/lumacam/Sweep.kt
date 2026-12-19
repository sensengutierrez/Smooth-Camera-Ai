package io.github.sensengutierrez.lumacam

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Builds a 360 degree panorama from frames taken while turning on the spot. Every frame comes with the phone's
 * attitude as a row-major 3x3 matrix from phone axes (x right, y up, z out of the screen) to world axes (z up).
 * [tanX] and [tanY] are the tangents of half the lens's view across and up.
 */
class Sweep(private val tanX: Float, private val tanY: Float, val w: Int = 3600, private val band: Float = 90f) {
    /** The canvas reaches [band] degrees up and down. */
    val h = (w * band / 180).toInt()
    private val high = 2 * band * RAD
    private val px = IntArray(w * h)
    private val weight = FloatArray(w * h)
    private val done = BooleanArray(w)
    /** How much of a sky or ground picture shows where it fades out near its own edges; 0 where it does not reach. */
    private var capAlpha: ByteArray? = null
    /** How far the pictures sit from where the sensors put them; grows in the course of a turn. */
    @Volatile var fixAz = 0f
        private set
    private var fixEl = 0f
    var frames = 0
        private set

    fun add(frame: ArrayPix, r: FloatArray) {
        val az = azimuth(r)
        if (frames > 0) align(frame, r, az)
        val reach = (REACH / 360f * w).toInt()
        val middle = ((az + fixAz) / TURN * w).toInt()
        val out = FloatArray(2)
        for (dx in -reach..reach) {
            val x = Math.floorMod(middle + dx, w)
            val near = 1 - abs(dx) / (reach + 1f)
            // Steep, so that each spot comes from one frame and only a narrow seam is blended; wide blends show doubles.
            val n2 = near * near
            val k0 = n2 * n2 * n2 * n2 * n2
            for (y in 0 until h) {
                if (!project(r, azOf(x) - fixAz, elOf(y) - fixEl, out)) continue
                // Fade towards the frame's upper and lower ends, which the next frame may see differently.
                // (or to its sides, when the phone is held across).
                val edge = smooth(0f, 0.04f, minOf(minOf(out[1], 1 - out[1]), minOf(out[0], 1 - out[0])) - 0.01f)
                val k = k0 * (0.02f + 0.98f * edge)
                val i = y * w + x
                val t = k / (weight[i] + k)
                weight[i] += k
                px[i] = mix(px[i], sample(frame, out[0], out[1]), t)
            }
            if (near > 0.3f) done[x] = true
        }
        frames++
    }

    /**
     * Adds one picture of the sky or of the ground to a finished circle. What the circle has seen stays; the new frame
     * fills what lies beyond it, matched in direction and brightness where the two overlap.
     */
    fun cap(frame: ArrayPix, r: FloatArray) {
        val up = elevation(r) > 0
        val out = FloatArray(2)
        // Columns that the circle missed are borrowed now; as gaps they would be painted over from top to bottom.
        val has = BooleanArray(w) { x -> (0 until h).any { weight[it * w + x] > 0f } }
        if (has.none { it }) return
        for (x in 0 until w) if (!has[x]) {
            var d = 1
            while (!has[Math.floorMod(x - d, w)] && !has[(x + d) % w]) d++
            val from = if (has[Math.floorMod(x - d, w)]) Math.floorMod(x - d, w) else (x + d) % w
            for (y in 0 until h) {
                px[y * w + x] = px[y * w + from]
                weight[y * w + x] = weight[y * w + from]
            }
        }
        // Per column, the last row that the circle has seen on this side.
        val rim = IntArray(w) { x ->
            var y = if (up) 0 else h - 1
            val step = if (up) 1 else -1
            while (y in 0 until h && weight[y * w + x] <= 0f) y += step
            y
        }
        val pts = ArrayList<FloatArray>()
        for (x in 0 until w step maxOf(1, w / 240)) for (d in 1..26 step 5) {
            val y = rim[x] + (if (up) d else -d) * h / 360
            if (y in 0 until h && weight[y * w + x] > 0f) pts += floatArrayOf(azOf(x), elOf(y), luma(px[y * w + x]), (y * w + x).toFloat())
        }
        fun cost(da: Float, de: Float): Float {
            var sum = 0f
            var bias = 0f
            var n = 0
            val diff = FloatArray(pts.size)
            for (p in pts) {
                if (!project(r, p[0] - da, p[1] - de, out)) continue
                val d = luma(sample(frame, out[0], out[1])) - p[2]
                diff[n++] = d
                bias += d
            }
            if (n < 40) return Float.MAX_VALUE
            bias /= n
            for (i in 0 until n) sum += minOf(abs(diff[i] - bias), 0.25f)
            return sum / n
        }
        var turn = fixAz
        var tip = fixEl
        val start = cost(turn, tip)
        if (start < Float.MAX_VALUE) {
            var best = start
            var bestA = turn
            var bestE = tip
            for (step in floatArrayOf(3f, 1f, 0.3f)) {
                val a0 = bestA
                val e0 = bestE
                for (i in -4..4) for (j in -2..2) {
                    val c = cost(a0 + i * step * RAD, e0 + j * step * RAD)
                    if (c < best) {
                        best = c
                        bestA = a0 + i * step * RAD
                        bestE = e0 + j * step * RAD
                    }
                }
            }
            if (best < start * 0.93f) {
                turn = bestA
                tip = bestE
            }
        }
        // The light of the two where they overlap.
        // One side of a room can be lit by the sun and the other by a lamp, so it is measured by direction, and a
        // direction passes into the common light towards the pole.
        val parts = 48
        val mine = Array(3) { FloatArray(parts + 1) }
        val theirs = Array(3) { FloatArray(parts + 1) }
        val many = IntArray(parts + 1)
        for (p in pts) if (project(r, p[0] - turn, p[1] - tip, out)) {
            val a = sample(frame, out[0], out[1])
            val b = px[p[3].toInt()]
            val part = (p[3].toInt() % w) * parts / w
            for (k in intArrayOf(part, parts)) {
                for (c in 0..2) {
                    mine[c][k] += (a ushr (16 - 8 * c) and 255).toFloat()
                    theirs[c][k] += (b ushr (16 - 8 * c) and 255).toFloat()
                }
                many[k]++
            }
        }
        val gain = FloatArray(3) { if (many[parts] < 40) 1f else ((theirs[it][parts] + 1) / (mine[it][parts] + 1)).coerceIn(0.7f, 1.4f) }
        // Where the two do not quite meet, the nearest spots on either side of the gap stand in for an overlap.
        val across = BooleanArray(parts) { many[it] < 3 }
        val step = if (up) -1 else 1
        for (x in 0 until w step maxOf(1, w / 240)) {
            val part = x * parts / w
            if (!across[part]) continue
            val d = (0..h / 12).firstOrNull { project(r, azOf(x) - turn, elOf(rim[x] + step * it) - tip, out) } ?: continue
            for (k in 1..26 step 5) {
                val y0 = rim[x] - step * k * h / 360
                val y1 = rim[x] + step * (d + k * h / 360)
                if (y0 !in 0 until h || y1 !in 0 until h || weight[y0 * w + x] <= 0f || !project(r, azOf(x) - turn, elOf(y1) - tip, out)) continue
                val a = sample(frame, out[0], out[1])
                val b = px[y0 * w + x]
                for (c in 0..2) {
                    mine[c][part] += (a ushr (16 - 8 * c) and 255).toFloat()
                    theirs[c][part] += (b ushr (16 - 8 * c) and 255).toFloat()
                }
                many[part]++
            }
        }
        val sides = Array(3) { c ->
            val raw = FloatArray(parts) {
                val most = if (across[it]) 1.4f else 1.9f
                val own = if (many[it] < 3) gain[c] else ((theirs[c][it] + 8) / (mine[c][it] + 8)).coerceIn(1 / most, most)
                // Across a gap the scene itself may change, so that is believed only in part.
                if (across[it]) gain[c] + (own - gain[c]) * 0.7f else own
            }
            FloatArray(parts) { k -> (raw[Math.floorMod(k - 1, parts)] + 2 * raw[k] + raw[(k + 1) % parts]) / 4 }
        }
        val fade = h / 36
        for (x in 0 until w) {
            val end = rim[x] + if (up) fade else -fade
            val rows = if (up) 0..minOf(h - 1, end) else maxOf(0, end)..h - 1
            val at = (x + 0.5f) / w * parts - 0.5f
            val k0 = kotlin.math.floor(at).toInt()
            val side = FloatArray(3) { c ->
                sides[c][Math.floorMod(k0, parts)] + (sides[c][Math.floorMod(k0 + 1, parts)] - sides[c][Math.floorMod(k0, parts)]) * (at - k0)
            }
            val span = maxOf(1, if (up) rim[x] else h - 1 - rim[x])
            for (y in rows) {
                if (!project(r, azOf(x) - turn, elOf(y) - tip, out)) continue
                val edge = smooth(0f, 0.06f, minOf(minOf(out[1], 1 - out[1]), minOf(out[0], 1 - out[0])) - 0.01f)
                val beyond = if (up) rim[x] - y else y - rim[x]
                val k = if (beyond > 0) 1f else smooth(-fade.toFloat(), 0f, beyond.toFloat()) * edge
                val q = sample(frame, out[0], out[1])
                val i = y * w + x
                val far = smooth(0f, 0.75f, beyond.toFloat() / span)
                fun light(c: Int) = (q ushr (16 - 8 * c) and 255) * (side[c] + (gain[c] - side[c]) * far)
                val lit = rgb(light(0), light(1), light(2))
                if (beyond <= 0) {
                    px[i] = mix(px[i], lit, k)
                    weight[i] = maxOf(weight[i], 1e-3f)
                    continue
                }
                // The picture's own edges fade out over a wide band, so it does not sit in the world like a box.
                val soft = smooth(0f, 0.3f, minOf(minOf(out[1], 1 - out[1]), minOf(out[0], 1 - out[0])) - 0.005f)
                if (weight[i] > 0f) {
                    px[i] = mix(px[i], lit, soft)
                } else if (soft >= 0.996f) {
                    px[i] = lit
                    weight[i] = 1e-3f
                } else if (soft > 0f) {
                    val a = capAlpha ?: ByteArray(w * h).also { capAlpha = it }
                    val had = a[i].toInt() and 255
                    val mine = (soft * 255).toInt()
                    if (mine > had) {
                        px[i] = if (had == 0) lit else mix(px[i], lit, soft)
                        a[i] = mine.toByte()
                    }
                }
            }
        }
    }

    /** Slices of [STEP] degrees in which something is still missing. */
    fun gaps(): List<Int> {
        val n = (360 / STEP).toInt()
        return (0 until n).filter { s -> (s * w / n until (s + 1) * w / n).any { !done[it] } }
    }

    /** Share of the circle that is covered. */
    fun covered() = done.count { it } / w.toFloat()

    /** Nudges the frame so that it matches what is there already; sensors alone are a degree or two off. */
    private fun align(frame: ArrayPix, r: FloatArray, az: Float) {
        val pts = ArrayList<FloatArray>()
        val out = FloatArray(2)
        for (i in -14..14) for (j in -12..12) {
            val a = az + fixAz + i * 1.5f * RAD
            val e = j * 3f * RAD
            val x = Math.floorMod((a / TURN * w).toInt(), w)
            val y = ((0.5f - e / high) * h).toInt().coerceIn(0, h - 1)
            if (weight[y * w + x] > 0f) pts += floatArrayOf(azOf(x), elOf(y), luma(px[y * w + x]))
        }
        if (pts.size < 60) return
        fun cost(da: Float, de: Float): Float {
            var sum = 0f
            var n = 0
            var bias = 0f
            val diff = FloatArray(pts.size)
            for (p in pts) {
                if (!project(r, p[0] - da, p[1] - de, out)) continue
                val d = luma(sample(frame, out[0], out[1])) - p[2]
                diff[n++] = d
                bias += d
            }
            if (n < pts.size / 2) return Float.MAX_VALUE
            bias /= n
            for (i in 0 until n) sum += minOf(abs(diff[i] - bias), 0.25f)
            return sum / n
        }
        var bestA = fixAz
        var bestE = fixEl
        val start = cost(bestA, bestE)
        var best = start
        for (step in floatArrayOf(0.8f, 0.3f, 0.1f)) {
            val a0 = bestA
            val e0 = bestE
            for (i in -3..3) for (j in -3..3) {
                val a = a0 + i * step * RAD
                val e = e0 + j * step * RAD
                val c = cost(a, e)
                if (c < best) {
                    best = c
                    bestA = a
                    bestE = e
                }
            }
        }
        // Plain walls give no hold: only believe a clear improvement, and never wander far.
        if (best < start * 0.93f && abs(bestA) < 12 * RAD && abs(bestE) < 8 * RAD) {
            fixAz = bestA
            fixEl = bestE
        }
    }

    private fun azOf(x: Int) = (x + 0.5f) / w * TURN
    private fun elOf(y: Int) = (0.5f - (y + 0.5f) / h) * high

    private fun project(r: FloatArray, az: Float, el: Float, out: FloatArray): Boolean {
        val c = cos(el)
        val dx = c * sin(az)
        val dy = c * cos(az)
        val dz = sin(el)
        val z = -(r[2] * dx + r[5] * dy + r[8] * dz)
        if (z < 0.1f) return false
        out[0] = 0.5f + (r[0] * dx + r[3] * dy + r[6] * dz) / z / (2 * tanX)
        out[1] = 0.5f - (r[1] * dx + r[4] * dy + r[7] * dz) / z / (2 * tanY)
        // The outermost pixels of camera frames are often damaged.
        return out[0] in 0.01f..0.99f && out[1] in 0.01f..0.99f
    }

    /** The whole sphere. What the camera never saw (straight up and down) is filled with calm colour. */
    fun finish(): ArrayPix {
        val seen = BooleanArray(w * h) { weight[it] > 0f }
        // The faded edges of the sky and ground pictures go over what fills the gap, once that is there.
        val a = capAlpha
        val soft = if (a == null) IntArray(0) else (0 until w * h).filter { !seen[it] && a[it].toInt() != 0 }.toIntArray()
        val colours = IntArray(soft.size) { px[soft[it]] }
        borrow(seen)
        bridge(seen)
        fill(seen, fromTop = true)
        fill(seen, fromTop = false)
        if (a != null) for (k in soft.indices) px[soft[k]] = mix(px[soft[k]], colours[k], (a[soft[k]].toInt() and 255) / 255f)
        return ArrayPix(w, h, px)
    }

    /**
     * Closes the strip that can stay open between the circle and a picture of the sky or ground. Nothing was seen there,
     * so it gets a gentle blend of the colours on either side, smoothed across neighbouring columns: a blend of each
     * column on its own makes streaks.
     */
    private fun bridge(seen: BooleanArray) {
        fun near(x: Int, y: Int, step: Int): Int {
            var r = 0
            var g = 0
            var b = 0
            var n = 0
            for (dx in -3..3) for (k in 1..5) {
                val yy = y + k * step
                val i = yy * w + Math.floorMod(x + dx * 2, w)
                if (yy !in 0 until h || !seen[i]) continue
                r += px[i] ushr 16 and 255
                g += px[i] ushr 8 and 255
                b += px[i] and 255
                n++
            }
            return if (n == 0) px[(y + step).coerceIn(0, h - 1) * w + x] else rgb(r / n.toFloat(), g / n.toFloat(), b / n.toFloat())
        }
        // One gap per column above the horizon and one below: [0] top, [1] bottom. from..to are the rows not seen.
        val from = Array(2) { IntArray(w) { -1 } }
        val to = Array(2) { IntArray(w) }
        val ends = Array(2) { Array(2) { Array(3) { FloatArray(w) } } }
        for (x in 0 until w) {
            var y = 0
            while (y < h && !seen[y * w + x]) y++
            while (y < h) {
                while (y < h && seen[y * w + x]) y++
                val start = y
                while (y < h && !seen[y * w + x]) y++
                if (y >= h) break
                val side = if ((start + y) / 2 < h / 2) 0 else 1
                if (from[side][x] >= 0 && to[side][x] - from[side][x] >= y - start) continue
                from[side][x] = start
                to[side][x] = y - 1
                val a = near(x, start, -1)
                val b = near(x, y - 1, 1)
                for (c in 0..2) {
                    ends[side][0][c][x] = (a ushr (16 - 8 * c) and 255).toFloat()
                    ends[side][1][c][x] = (b ushr (16 - 8 * c) and 255).toFloat()
                }
            }
        }
        val reach = maxOf(4, w / 30)
        // Each side's own colour shows only in the first few degrees of the gap.
        val own = h / 180f * 2.5f
        val added = ArrayList<Int>()
        for (side in 0..1) {
            val has = BooleanArray(w) { from[side][it] >= 0 }
            if (has.none { it }) continue
            // The ends, averaged over the columns around that have a gap too.
            val calm = Array(2) { e -> Array(3) { c ->
                val v = ends[side][e][c]
                val sum = DoubleArray(3 * w + 1)
                val many = IntArray(3 * w + 1)
                for (i in 0 until 3 * w) {
                    sum[i + 1] = sum[i] + if (has[i % w]) v[i % w] else 0f
                    many[i + 1] = many[i] + if (has[i % w]) 1 else 0
                }
                FloatArray(w) { x ->
                    val n = many[x + w + reach + 1] - many[x + w - reach]
                    if (n == 0) v[x] else ((sum[x + w + reach + 1] - sum[x + w - reach]) / n).toFloat()
                }
            } }
            for (x in 0 until w) if (has[x]) {
                val y0 = from[side][x]
                val y1 = to[side][x]
                for (y in y0..y1) {
                    val t = smooth(0f, 1f, (y - y0 + 1f) / (y1 - y0 + 2f))
                    // Close to either side its own colour shows a little, so the blend starts without a step.
                    val nearA = kotlin.math.exp(-(y - y0) / own)
                    val nearB = kotlin.math.exp(-(y1 - y) / own)
                    fun v(c: Int): Float {
                        val base = calm[0][c][x] + (calm[1][c][x] - calm[0][c][x]) * t
                        return base + (ends[side][0][c][x] - calm[0][c][x]) * nearA + (ends[side][1][c][x] - calm[1][c][x]) * nearB
                    }
                    px[y * w + x] = rgb(v(0), v(1), v(2))
                    added += y * w + x
                }
            }
        }
        for (i in added) seen[i] = true
    }

    private fun borrow(seen: BooleanArray) {
        // Columns that were missed take the nearest seen column.
        val has = BooleanArray(w) { x -> (0 until h).any { seen[it * w + x] } }
        if (has.any { it }) for (x in 0 until w) if (!has[x]) {
            var d = 1
            while (d < w && !has[Math.floorMod(x - d, w)] && !has[(x + d) % w]) d++
            val s = if (has[Math.floorMod(x - d, w)]) Math.floorMod(x - d, w) else (x + d) % w
            for (y in 0 until h) {
                px[y * w + x] = px[y * w + s]
                seen[y * w + x] = seen[y * w + s]
            }
        }
    }

    /** Only what was seen, cut straight: an ordinary panorama of any width. */
    fun flat(): ArrayPix? {
        // The widest unseen stretch is where the panorama ends and begins.
        var gap = 0
        var start = 0
        var run = 0
        for (i in 0 until 2 * w) {
            if (done[i % w]) run = 0 else if (++run > gap) {
                gap = minOf(run, w)
                start = (i + 1) % w
            }
        }
        val wide = w - gap
        if (wide < w / 40) return null
        // Slices skipped in a hasty turn are borrowed from their neighbours below; they must not spoil the rest.
        val taken = (0 until wide).map { (start + it) % w }.filter { done[it] }
        fun good(y: Int) = taken.count { weight[y * w + it] > 0f } > taken.size * 0.97f
        val middle = (0 until h).filter(::good)
        if (middle.isEmpty()) return null
        val centre = middle[middle.size / 2]
        var top = centre
        var bottom = centre
        while (top > 0 && good(top - 1)) top--
        while (bottom < h - 1 && good(bottom + 1)) bottom++
        val seen = BooleanArray(w * h) { weight[it] > 0f }
        borrow(seen)
        fill(seen, fromTop = true)
        fill(seen, fromTop = false)
        val tall = bottom - top + 1
        return ArrayPix(wide, tall, IntArray(wide * tall) { px[(top + it / wide) * w + (start + it % wide) % w] })
    }

    private fun fill(seen: BooleanArray, fromTop: Boolean) {
        val edge = IntArray(w)
        val sums = Array(3) { DoubleArray(w * 3 + 1) }
        val colour = Array(3) { FloatArray(w) }
        for (x in 0 until w) {
            var y = if (fromTop) 0 else h - 1
            val step = if (fromTop) 1 else -1
            while (y in 0 until h && !seen[y * w + x]) y += step
            edge[x] = y
            val at = (y + step * 6).coerceIn(0, h - 1)
            var n = 0
            for (k in 0..11) {
                val yy = at + step * k
                if (yy !in 0 until h || !seen[yy * w + x]) continue
                for (c in 0..2) colour[c][x] += (px[yy * w + x] ushr (16 - 8 * c) and 255).toFloat()
                n++
            }
            if (n > 0) for (c in 0..2) colour[c][x] /= n.toFloat()
        }
        // Single odd columns would fan out into streaks.
        for (c in 0..2) {
            val was = colour[c].clone()
            val near = FloatArray(11)
            for (x in 0 until w) {
                for (k in 0..10) near[k] = was[Math.floorMod(x + (k - 5) * 4, w)]
                near.sort()
                colour[c][x] = near[5]
            }
        }
        if (fromTop) {
            // A tower that leaves the picture must not smear across the sky: pull odd columns towards the usual colour.
            val usual = FloatArray(3) { c -> colour[c].sortedArray()[w / 2] }
            for (x in 0 until w) {
                val off = (0..2).maxOf { abs(colour[it][x] - usual[it]) }
                val k = 0.85f * smooth(25f, 60f, off)
                for (c in 0..2) colour[c][x] += (usual[c] - colour[c][x]) * k
            }
        }
        for (c in 0..2) for (i in 0 until w * 3) sums[c][i + 1] = sums[c][i] + colour[c][i % w]
        for (x in 0 until w) {
            val gap = if (fromTop) edge[x] else h - 1 - edge[x]
            for (k in -10 until gap) {
                // k counts from the seen part outwards; negative values soften the border.
                val y = if (fromTop) edge[x] - 1 - k else edge[x] + 1 + k
                if (y !in 0 until h) continue
                val far = (k + 10f) / (gap + 10f)
                val r = (4 + (w / 2 - 5) * far * far).toInt()
                val a = x + w - r
                val b = x + w + r + 1
                fun v(c: Int) = ((sums[c][b] - sums[c][a]) / (b - a)).toFloat()
                val i = y * w + x
                px[i] = if (k >= 0) rgb(v(0), v(1), v(2)) else mix(px[i], rgb(v(0), v(1), v(2)), (k + 11) / 11f)
            }
        }
    }

    companion object {
        private const val RAD = (PI / 180).toFloat()
        private const val TURN = (2 * PI).toFloat()
        /** Degrees a frame contributes to either side of where it looks; frames come every [STEP] degrees. */
        private const val REACH = 7f
        const val STEP = 5f

        /** Where the back camera looks, clockwise from the world's y axis, in radians. */
        fun azimuth(r: FloatArray) = atan2(-r[2], -r[5])
        fun elevation(r: FloatArray) = asin((-r[8]).coerceIn(-1f, 1f))

        /**
         * Bends a finished panorama of any width all the way round, for a planet without a full turn. The ends are
         * blended into each other, and what lies above and below is filled with calm colour.
         */
        fun wrap(pano: ArrayPix, w: Int = 2880): ArrayPix {
            val s = Sweep(1f, 1f, w)
            // The same scale up and down as around, as long as it stays clear of the poles.
            val lap = 0.07f
            val around = pano.w * (1 - lap)
            val tall = minOf((pano.h / around * w).toInt(), s.h * 3 / 5)
            val top = s.h * 53 / 100 - tall / 2
            for (j in 0 until tall) for (x in 0 until w) {
                val u = (x + 0.5f) / w * (1 - lap)
                val v = (j + 0.5f) / tall
                var p = sample(pano, u, v)
                // The last stretch of the picture fades into its beginning.
                if (u < lap) p = mix(sample(pano, u + 1 - lap, v), p, smooth(0f, lap, u))
                val i = (top + j) * w + x
                s.px[i] = p
                s.weight[i] = 1f
            }
            s.done.fill(true)
            return s.finish()
        }

        /**
         * The axes for a panorama that goes up and down instead of around: turns the world so that tilting the phone,
         * which looked along [r] at the start, becomes turning on the spot. Multiply attitudes with it from the left.
         */
        fun tipped(r: FloatArray): FloatArray {
            val a = azimuth(r)
            val fx = sin(a)
            val fy = cos(a)
            // New x is down, new y is ahead, new z is to the right.
            return floatArrayOf(0f, 0f, -1f, fx, fy, 0f, fy, -fx, 0f)
        }

        fun times(a: FloatArray, b: FloatArray) =
            FloatArray(9) { i -> (0..2).sumOf { (a[i / 3 * 3 + it] * b[it * 3 + i % 3]).toDouble() }.toFloat() }

        /** Stands a tipped panorama upright again. */
        fun stand(p: ArrayPix) = ArrayPix(p.h, p.w).also { out ->
            for (y in 0 until p.h) for (x in 0 until p.w) out.px[x * out.w + p.h - 1 - y] = p.px[y * p.w + x]
        }

        /**
         * Rolls the panorama up. The planet has the ground in the middle and [front] (radians) at the top; the
         * tunnel has the sky in the middle and [front] at the bottom.
         */
        /**
         * Light and colour are fixed for the whole turn, and a camera that had not settled yet fixes them dark and orange.
         * Brings the world most of the way back to neutral and lifts it when it is dim.
         */
        fun balance(p: ArrayPix) {
            val sum = DoubleArray(3)
            var n = 0
            // The middle band only: sky and floor are filled in and would count twice.
            for (y in p.h / 4 until p.h * 3 / 4 step 3) for (x in 0 until p.w step 3) {
                val q = p.px[y * p.w + x]
                for (c in 0..2) sum[c] += (q ushr (16 - 8 * c) and 255).toDouble()
                n++
            }
            if (n == 0) return
            val mean = DoubleArray(3) { sum[it] / n }
            val grey = mean.average()
            if (grey < 4) return
            val gain = DoubleArray(3) { Math.pow(grey / mean[it].coerceAtLeast(1.0), 0.8).coerceIn(0.65, 1.7) }
            val lit = mean.indices.sumOf { mean[it] * gain[it] } / 3
            // A gamma rather than a gain, so that lamps do not burn out.
            val gamma = if (lit >= 105) 1.0 else (Math.log(105 / 255.0) / Math.log(lit / 255.0)).coerceIn(0.7, 1.0)
            val table = Array(3) { c -> IntArray(256) { v -> (255 * Math.pow((v * gain[c] / 255).coerceAtMost(1.0), gamma) + 0.5).toInt() } }
            for (i in p.px.indices) {
                val q = p.px[i]
                p.px[i] = (255 shl 24) or (table[0][q ushr 16 and 255] shl 16) or (table[1][q ushr 8 and 255] shl 8) or table[2][q and 255]
            }
        }

        /** Softens what lies straight below, where the hand, the holder or the stick show, a little. */
        /**
         * The ground straight below the photographer shows their own legs and feet. With a selfie standing there instead,
         * it becomes plain floor: the colours of the floor around, smoothed, fading in from [from] degrees below the horizon.
         */
        fun clearNadir(p: ArrayPix, from: Float = 60f) {
            val w = p.w
            val h = p.h
            val y0 = (h * (90 + from) / 180f).toInt().coerceIn(1, h - 1)
            val ring = (h * (90 + from - 4) / 180f).toInt().coerceIn(0, h - 1)
            // The floor colour round the ring, averaged over a wide arc so nothing in it shows.
            val reach = maxOf(2, w / 12)
            val sums = DoubleArray(3)
            val floor = Array(3) { FloatArray(w) }
            for (k in -reach..reach) for (c in 0..2) sums[c] += (p.px[ring * w + Math.floorMod(k, w)] ushr (16 - 8 * c) and 255).toDouble()
            for (x in 0 until w) {
                for (c in 0..2) floor[c][x] = (sums[c] / (2 * reach + 1)).toFloat()
                val out = p.px[ring * w + Math.floorMod(x - reach, w)]
                val inn = p.px[ring * w + Math.floorMod(x + reach + 1, w)]
                for (c in 0..2) sums[c] += ((inn ushr (16 - 8 * c) and 255) - (out ushr (16 - 8 * c) and 255)).toDouble()
            }
            val pole = FloatArray(3) { c -> floor[c].average().toFloat() }
            val span = h - y0
            for (y in y0 until h) {
                val t = (y - y0).toFloat() / span
                // Fades in over the first sixth, then all floor, turning to one colour at the very bottom.
                val k = smooth(0f, 0.17f, t)
                val toPole = smooth(0.3f, 1f, t)
                for (x in 0 until w) {
                    val i = y * w + x
                    val q = p.px[i]
                    fun v(c: Int): Float {
                        val f = floor[c][x] + (pole[c] - floor[c][x]) * toPole
                        val own = (q ushr (16 - 8 * c) and 255).toFloat()
                        return own + (f - own) * k
                    }
                    p.px[i] = rgb(v(0), v(1), v(2))
                }
            }
        }

        fun soften(p: ArrayPix) {
            val w = p.w
            val from = (p.h * (90 + 58) / 180f).toInt()
            val row = IntArray(w)
            val sums = IntArray(3)
            for (y in from until p.h) {
                val t = smooth(0f, 1f, (y - from).toFloat() / (p.h - from))
                val r = (t * w / 40).toInt() + 1
                System.arraycopy(p.px, y * w, row, 0, w)
                sums.fill(0)
                for (k in -r..r) {
                    val q = row[Math.floorMod(k, w)]
                    for (c in 0..2) sums[c] += q ushr (16 - 8 * c) and 255
                }
                val n = 2 * r + 1f
                val keep = 1 - 0.8f * t
                for (x in 0 until w) {
                    val q = row[x]
                    p.px[y * w + x] = rgb(
                        (q ushr 16 and 255) * keep + sums[0] / n * (1 - keep),
                        (q ushr 8 and 255) * keep + sums[1] / n * (1 - keep),
                        (q and 255) * keep + sums[2] / n * (1 - keep),
                    )
                    val out = row[Math.floorMod(x - r, w)]
                    val inn = row[Math.floorMod(x + r + 1, w)]
                    for (c in 0..2) sums[c] += (inn ushr (16 - 8 * c) and 255) - (out ushr (16 - 8 * c) and 255)
                }
            }
        }

        fun roll(pano: ArrayPix, dst: Pix, front: Float, tunnel: Boolean) {
            val w = dst.w
            val h = dst.h
            val half = minOf(w, h) / 2f
            val horizon = if (tunnel) 0.82f else 0.5f
            Bands.run(h, 16, { IntArray(w * 16) }) { buf, y0, rows ->
                for (j in 0 until rows) for (x in 0 until w) {
                    var r = 0
                    var g = 0
                    var b = 0
                    for (s in 0..3) {
                        val dx = (x + (if (s and 1 == 0) 0.25f else 0.75f) - w / 2f) / half
                        val dy = (y0 + j + (if (s and 2 == 0) 0.25f else 0.75f) - h / 2f) / half
                        val a = 2 * atan(hypot(dx, dy) / horizon) / PI.toFloat()
                        val v = if (tunnel) a else 1 - a
                        // Seen from inside the tunnel, right stays right.
                        val az = front + if (tunnel) atan2(dx, dy) else atan2(dx, -dy)
                        val u = az / TURN - kotlin.math.floor(az / TURN)
                        val p = sample(pano, u, v)
                        r += p ushr 16 and 255
                        g += p ushr 8 and 255
                        b += p and 255
                    }
                    buf[j * w + x] = rgb(r / 4f, g / 4f, b / 4f)
                }
                dst.write(y0, rows, buf)
            }
        }

        private fun mix(p: Int, q: Int, t: Float): Int = rgb(
            (p ushr 16 and 255) + ((q ushr 16 and 255) - (p ushr 16 and 255)) * t,
            (p ushr 8 and 255) + ((q ushr 8 and 255) - (p ushr 8 and 255)) * t,
            (p and 255) + ((q and 255) - (p and 255)) * t,
        )

        private fun sample(s: ArrayPix, u: Float, v: Float): Int {
            val x = (u * s.w - 0.5f).coerceIn(0f, s.w - 1.001f)
            val y = (v * s.h - 0.5f).coerceIn(0f, s.h - 1.001f)
            val i = y.toInt() * s.w + x.toInt()
            val ax = x - x.toInt()
            return mix(mix(s.px[i], s.px[i + 1], ax), mix(s.px[i + s.w], s.px[i + s.w + 1], ax), y - y.toInt())
        }
    }
}
