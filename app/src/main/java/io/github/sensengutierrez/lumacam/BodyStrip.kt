package io.github.sensengutierrez.lumacam

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Where a picture that was joined from a tilting phone looks: rows are equal steps of the angle up and down, [per]
 * pixels to a radian, columns the distance to the side in the same measure.
 */
class Arc(val per: Float)

/**
 * A whole person from arm's length. No camera sees that much at once, so the phone is tilted from the face down to the
 * feet and the frames are laid over each other on a drum around the phone, the picture that a 360 degree camera in that
 * hand would have of its owner. [tanX], [tanY]: tangents of half the view, upright.
 */
class BodyStrip(private val tanX: Float, private val tanY: Float, private val per: Float = 620f) {
    private val w = (2 * tanX * per).toInt() / 2 * 2
    private val h = ((TOP - LOW) * per).toInt()
    private val sum = Array(3) { FloatArray(w * h) }
    private val weight = FloatArray(w * h)
    private var ahead: FloatArray? = null
    private var dTheta = 0f
    private var dSide = 0f

    /** Lowest and highest direction of the middle of a frame so far. */
    var lowest = 9f
        private set
    var highest = -9f
        private set
    var frames = 0
        private set

    /** Up or down angle of the way the camera looks, seen from the side of the person; [r] as for [add]. */
    fun angle(r: FloatArray): Float {
        val f = ahead ?: heading(r)
        return atan2(-r[8], -(r[2] * f[0] + r[5] * f[1]))
    }

    private fun heading(r: FloatArray): FloatArray {
        // Looking steeply down, the upper edge of the picture tells better which way is ahead.
        val steep = hypot(r[2], r[5]) < 0.35f
        val x = if (steep) r[1] else -r[2]
        val y = if (steep) r[4] else -r[5]
        val n = hypot(x, y).coerceAtLeast(1e-4f)
        return floatArrayOf(x / n, y / n)
    }

    private fun spot(r: FloatArray, side: Float, theta: Float, out: FloatArray): Boolean {
        val f = ahead!!
        val c = cos(theta)
        val x = side * f[1] + c * f[0]
        val y = -side * f[0] + c * f[1]
        val z = sin(theta)
        val deep = -(r[2] * x + r[5] * y + r[8] * z)
        if (deep < 0.2f) return false
        out[0] = 0.5f + (r[0] * x + r[3] * y + r[6] * z) / deep / tanX / 2
        out[1] = 0.5f - (r[1] * x + r[4] * y + r[7] * z) / deep / tanY / 2
        return out[0] > 0.004f && out[0] < 0.996f && out[1] > 0.004f && out[1] < 0.996f
    }

    /** [r]: row-major turn from the camera's axes (right, up, towards the viewer) to the world's with the third one up. */
    fun add(frame: ArrayPix, r: FloatArray) {
        if (ahead == null) ahead = heading(r)
        val mid = angle(r)
        val half = kotlin.math.atan(tanY)
        val gain = floatArrayOf(1f, 1f, 1f)
        if (frames > 0) align(frame, r, mid, half, gain)
        val y0 = ((TOP - (mid + dTheta) - half * 1.15f) * per).toInt().coerceIn(0, h)
        val y1 = ((TOP - (mid + dTheta) + half * 1.15f) * per).toInt().coerceIn(0, h)
        // The face comes from the one frame in which the person knew they were being photographed.
        val bonus = if (frames == 0) 30f else 1f
        val first = frames == 0
        parallelRows(y1 - y0) { k ->
            val out = FloatArray(2)
            val y = y0 + k
            val theta = TOP - (y + 0.5f) / per - dTheta
            for (x in 0 until w) {
                if (!spot(r, (x + 0.5f - w / 2f) / per - dSide, theta, out)) continue
                val v = 1 - abs(2 * out[1] - 1)
                val u = 1 - abs(2 * out[0] - 1)
                val edge = smooth(0f, 0.12f, v) * smooth(0f, 0.05f, u)
                var q = 0.02f + v
                q *= q * q
                val g = (edge * q * q * if (first) bonus * smooth(0.1f, 0.5f, v) + 0.01f else 1f).coerceAtLeast(1e-9f)
                val p = sample(frame, out[0], out[1])
                val i = y * w + x
                sum[0][i] += (p ushr 16 and 255) * gain[0] * g
                sum[1][i] += (p ushr 8 and 255) * gain[1] * g
                sum[2][i] += (p and 255) * gain[2] * g
                weight[i] += g
            }
        }
        lowest = minOf(lowest, mid)
        highest = maxOf(highest, mid)
        frames++
    }

    /** The hand that tilts the phone also moves it, so the sensors alone would tear the person; the pictures decide. */
    private fun align(frame: ArrayPix, r: FloatArray, mid: Float, half: Float, gain: FloatArray) {
        val out = FloatArray(2)
        fun cost(dt: Float, ds: Float, fine: Int, gains: FloatArray?): Float {
            var n = 0
            var a = 0f
            var b = 0f
            var aa = 0f
            var bb = 0f
            var ab = 0f
            val ca = FloatArray(3)
            val cb = FloatArray(3)
            var t = mid + half * 0.9f
            val step = half / fine
            while (t > mid - half * 0.9f) {
                var s = -tanX * 0.72f
                while (s < tanX * 0.72f) {
                    if (spot(r, s, t, out)) {
                        val x = ((s + ds) * per + w / 2f).toInt()
                        val y = ((TOP - t - dt) * per).toInt()
                        if (x in 0 until w && y in 0 until h && weight[y * w + x] > 0) {
                            val i = y * w + x
                            val p = sample(frame, out[0], out[1])
                            var la = 0f
                            var lb = 0f
                            for (c in 0..2) {
                                val va = (p ushr (16 - 8 * c) and 255).toFloat()
                                val vb = sum[c][i] / weight[i]
                                la += va
                                lb += vb
                                ca[c] += va
                                cb[c] += vb
                            }
                            a += la; b += lb; aa += la * la; bb += lb * lb; ab += la * lb
                            n++
                        }
                    }
                    s += step
                }
                t -= step
            }
            if (n < 60) return 9f
            if (gains != null) for (c in 0..2) gains[c] = ((cb[c] + 1) / (ca[c] + 1)).coerceIn(0.75f, 1.33f)
            // One minus the correlation: does not mind that the camera got brighter in between.
            val va = aa - a * a / n
            val vb = bb - b * b / n
            return if (va < n * 20f || vb < n * 20f) 1f else 1 - (ab - a * b / n) / kotlin.math.sqrt(va * vb)
        }
        val was = cost(dTheta, dSide, 16, null)
        var best = was
        var bt = dTheta
        var bs = dSide
        fun search(range: Int, stepT: Float, stepS: Float, fine: Int) {
            val t0 = bt
            val s0 = bs
            best = cost(t0, s0, fine, null)
            for (i in -range..range) for (j in -range..range) {
                val t = t0 + i * stepT
                val s = s0 + j * stepS
                if (abs(t) > 0.4f || abs(s) > 0.25f) continue
                // Far-off answers have to be better to be believed.
                val c = cost(t, s, fine, null) + 0.25f * (abs(t - dTheta) + abs(s - dSide))
                if (c < best) { best = c; bt = t; bs = s }
            }
        }
        search(6, 0.018f, 0.014f, 16)
        search(3, 0.006f, 0.005f, 22)
        search(3, 0.0016f, 0.0016f, 30)
        if (best < was - 0.01f || best < 0.1f) {
            dTheta = bt
            dSide = bs
        }
        cost(dTheta, dSide, 16, gain)
    }

    /** The joined picture, or null when hardly anything was seen. */
    fun finish(): ArrayPix? {
        fun seen(y: Int) = (w / 5 until w * 4 / 5 step 4).count { weight[y * w + it] > 0 } > w * 3 / 5 / 4 * 0.8f
        val y0 = (0 until h).firstOrNull(::seen) ?: return null
        val y1 = (h - 1 downTo 0).first(::seen)
        if (y1 - y0 < per / 3) return null
        val out = ArrayPix(w, y1 - y0 + 1)
        parallelRows(out.h) { k ->
            val o = (y0 + k) * w
            var last = -1
            for (x in 0 until w) if (weight[o + x] > 0) {
                val g = 1 / weight[o + x]
                val p = rgb(sum[0][o + x] * g, sum[1][o + x] * g, sum[2][o + x] * g)
                // Corners that no frame reached take the colour beside them.
                if (last < 0) for (b in 0 until x) out.px[k * w + b] = p
                else for (b in last + 1 until x) out.px[k * w + b] = out.px[k * w + last]
                out.px[k * w + x] = p
                last = x
            }
            if (last in 0 until w - 1) for (b in last + 1 until w) out.px[k * w + b] = out.px[k * w + last]
        }
        return out
    }

    val arc get() = Arc(per)

    companion object {
        private const val TOP = (65 * PI / 180).toFloat()
        private const val LOW = (-115 * PI / 180).toFloat()

        /** The attitude of the front camera from that of the phone: it looks the other way. */
        fun front(r: FloatArray) = floatArrayOf(-r[0], r[1], -r[2], -r[3], r[4], -r[5], -r[6], r[7], -r[8])

        private fun sample(s: ArrayPix, u: Float, v: Float): Int {
            val x = (u * s.w - 0.5f).coerceIn(0f, s.w - 1.001f)
            val y = (v * s.h - 0.5f).coerceIn(0f, s.h - 1.001f)
            val i = y.toInt() * s.w + x.toInt()
            val ax = ((x - x.toInt()) * 256).toInt()
            val ay = ((y - y.toInt()) * 256).toInt()
            fun mix(a: Int, b: Int, t: Int): Int {
                val rb = ((a and 0xFF00FF) * (256 - t) + (b and 0xFF00FF) * t) ushr 8 and 0xFF00FF
                val g = ((a and 0xFF00) * (256 - t) + (b and 0xFF00) * t) ushr 8 and 0xFF00
                return rb or g
            }
            return mix(mix(s.px[i], s.px[i + 1], ax), mix(s.px[i + s.w], s.px[i + s.w + 1], ax), ay)
        }

        /** Direction (azimuth, elevation) of a point on the drum. */
        fun direction(side: Float, theta: Float, out: FloatArray) {
            val c = cos(theta)
            out[0] = atan2(side, c)
            out[1] = asin((sin(theta) / kotlin.math.sqrt(1 + side * side)).coerceIn(-1f, 1f))
        }
    }

    private fun parallelRows(n: Int, row: (Int) -> Unit) = Bands.run(n, 24, {}) { _, from, rows -> for (y in from until from + rows) row(y) }
}
