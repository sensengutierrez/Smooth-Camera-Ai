package io.github.sensengutierrez.lumacam

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/** The geometry of a rolled-up world that is [w] x [h] pixels; the same as in [Sweep.roll]. Angles are in radians. */
class Globe(val w: Int, val h: Int, val tunnel: Boolean) {
    private val half = minOf(w, h) / 2f
    private val horizon = if (tunnel) 0.82f else 0.5f

    /** Where the direction shows in the picture. Azimuth 0 is up on a planet and down in a tunnel. */
    fun spot(az: Float, el: Float, out: FloatArray, at: Int) {
        val a = (if (tunnel) (PI / 2).toFloat() - el else (PI / 2).toFloat() + el).coerceIn(0f, 3.1f)
        val r = tan(a / 2) * horizon * half
        out[at] = w / 2f + r * sin(az)
        out[at + 1] = h / 2f + r * cos(az) * if (tunnel) 1 else -1
    }

    /** The direction (azimuth, elevation) that shows at [x], [y]. */
    fun direction(x: Float, y: Float): FloatArray {
        val dx = (x - w / 2f) / half
        val dy = (y - h / 2f) / half
        val a = 2 * atan(hypot(dx, dy) / horizon)
        return floatArrayOf(if (tunnel) atan2(dx, dy) else atan2(dx, -dy), if (tunnel) (PI / 2).toFloat() - a else a - (PI / 2).toFloat())
    }

    fun fromCentre(x: Float, y: Float) = hypot(x - w / 2f, y - h / 2f) / half
}

/**
 * How the camera was held for a photo: [r] turns the camera's axes (right, up, towards the viewer) into the world's with the
 * third one up, row-major; [tanX], [tanY] are tangents of half the view. A selfie from above can then go exactly where a
 * 360 degree camera in that hand would have seen the person: around the middle of a planet.
 */
class Seen(val r: FloatArray, val tanX: Float, val tanY: Float) {
    /** Right, ahead and up of the person, flat on the ground. */
    val frame: FloatArray by lazy {
        // Looking steeply down, the upper edge of the picture tells better which way is ahead.
        val steep = hypot(r[2], r[5]) < 0.35f
        var fx = if (steep) r[1] else -r[2]
        var fy = if (steep) r[4] else -r[5]
        val n = hypot(fx, fy).coerceAtLeast(1e-4f)
        fx /= n
        fy /= n
        floatArrayOf(fy, -fx, fx, fy)
    }

    /** Direction of the photo's point [u], [v] (0..1 from the top left), seen [size] times larger, as right, ahead, up. */
    fun ray(u: Float, v: Float, size: Float, out: FloatArray) {
        val cx = (u - 0.5f) * 2 * tanX * size
        val cy = (0.5f - v) * 2 * tanY * size
        val x = r[0] * cx + r[1] * cy - r[2]
        val y = r[3] * cx + r[4] * cy - r[5]
        val z = r[6] * cx + r[7] * cy - r[8]
        val n = kotlin.math.sqrt(x * x + y * y + z * z)
        val f = frame
        out[0] = (x * f[0] + y * f[1]) / n
        out[1] = (x * f[2] + y * f[3]) / n
        out[2] = z / n
    }
}

/** How a photo of a person hangs in the world: direction, elevation of the top of the head, size, and lean. */
class Pose(var az: Float, var top: Float, var size: Float, var lean: Float = 0f)

/**
 * A person cut out of a photo that is [photoW] x [photoH]. [px] covers the box from ([left], [top]) on; its lower
 * [tail] of height is no photo but what the person becomes below its edge: arms and body run on towards the ground, as they do
 * in the picture of a 360 degree camera. Sides that the photo has cut off fade out.
 */
class Figure(
    val px: ArrayPix, val left: Int, val top: Int, val photoW: Int, val photoH: Int, val tail: Boolean,
    /** Does the photo cut off the body? */
    val cropped: Boolean,
    /** Mean colour of what was behind the person. */
    val around: FloatArray,
    /** Set when the photo was joined by [BodyStrip]. */
    val arc: Arc? = null,
    /** Set when it is known how the camera was held. */
    val seen: Seen? = null,
) {
    private val body get() = if (tail) px.h * ROWS / (ROWS + TAIL) else px.h

    /** How it looks right without anybody moving it. */
    fun pose(tunnel: Boolean): Pose {
        if (seen != null) {
            if (!tunnel) return Pose(0f, 0f, 1.15f)
            // In a tunnel the ground lies along its edge, so the person is raised until their lowest part shows.
            val d = FloatArray(3)
            seen.ray((left + px.w / 2f) / photoW, (top + body.toFloat()) / photoH, 1f, d)
            val low = asin(d[2].coerceIn(-1f, 1f))
            return Pose(0f, (-28 * RAD - low).coerceIn(0f, 1.3f), 1f)
        }
        if (arc != null) {
            // Seen from the hand: on a planet the feet stand near its middle, in a tunnel they reach its edge.
            val span = body / arc.per
            if (tunnel) return Pose(0f, 48 * RAD, (68 * RAD / span).coerceIn(0.4f, 1.1f))
            return Pose(0f, 27 * RAD, if (tail) 1.25f else (109 * RAD / span).coerceIn(0.7f, 1.7f))
        }
        if (cropped) return if (tunnel) Pose(0f, 42 * RAD, 1f) else Pose(0f, 25 * RAD, 1.35f)
        // All of them: standing on the ground, with the head against the sky.
        val ty = reach()[1]
        val span = atan((0.5f - top.toFloat() / photoH) * 2 * ty) - atan((0.5f - (top + body).toFloat() / photoH) * 2 * ty)
        return if (tunnel) Pose(0f, 38 * RAD, 56 * RAD / span) else Pose(0f, 30 * RAD, 52 * RAD / span)
    }

    /** Tangents of half the view of a usual front camera. */
    private fun reach(): FloatArray {
        val k = 0.69f / maxOf(photoW, photoH)
        return floatArrayOf(photoW * k, photoH * k)
    }

    /** The corners of a net of [COLS] x rows patches over [px], bent into the world. [drop] lowers all of it (radians). */
    fun net(globe: Globe, pose: Pose, drop: Float = 0f): FloatArray {
        val (tx, ty) = reach()
        val rows = rows
        val out = FloatArray((COLS + 1) * (rows + 1) * 2)
        val first = (0.5f - top.toFloat() / photoH) * 2 * ty * pose.size
        val e0 = pose.top - atan(first)
        val cosL = cos(pose.lean)
        val sinL = sin(pose.lean)
        // They turn about their own middle.
        val midX = ((left + px.w / 2f) / photoW - 0.5f) * 2 * tx * pose.size
        val midY = (0.5f - (top + body / 2f) / photoH) * 2 * ty * pose.size
        val dir = FloatArray(2)
        val ray = FloatArray(3)
        val cosP = cos(pose.top)
        val sinP = sin(pose.top)
        fun look(x: Float, y: Float) {
            if (seen != null) {
                seen.ray(x / photoW, y / photoH, pose.size, ray)
                // Raised about the person's own sideways line, then leaned about the way ahead.
                val ahead = ray[1] * cosP - ray[2] * sinP
                val up0 = ray[1] * sinP + ray[2] * cosP
                val side = ray[0] * cosL + up0 * sinL
                val up = -ray[0] * sinL + up0 * cosL
                dir[0] = atan2(side, ahead)
                dir[1] = asin(up.coerceIn(-1f, 1f))
                return
            }
            if (arc != null) {
                val k = pose.size / arc.per
                val side = (x - left - px.w / 2f) * k
                val down = (y - top - body / 2f) * k
                BodyStrip.direction(side * cosL - down * sinL, pose.top - body / 2f * k - side * sinL - down * cosL, dir)
                return
            }
            val sx = (x / photoW - 0.5f) * 2 * tx * pose.size - midX
            val sy = (0.5f - y / photoH) * 2 * ty * pose.size - midY
            val rx = midX + sx * cosL + sy * sinL
            val ry = midY - sx * sinL + sy * cosL
            val ahead = cos(e0) - ry * sin(e0)
            val up = sin(e0) + ry * cos(e0)
            dir[0] = atan2(rx - midX, ahead)
            dir[1] = asin((up / kotlin.math.sqrt((rx - midX) * (rx - midX) + ahead * ahead + up * up)).coerceIn(-1f, 1f))
        }
        var i = 0
        for (r in 0..rows) for (c in 0..COLS) {
            look(left + px.w * c / COLS.toFloat(), top + body * minOf(r, ROWS) / ROWS.toFloat())
            var el = dir[1]
            if (r > ROWS) el += (-88 * RAD - el) * (r - ROWS) / TAIL
            globe.spot(dir[0] + pose.az, el - drop, out, i)
            i += 2
        }
        return out
    }

    val rows get() = if (tail) ROWS + TAIL else ROWS

    companion object {
        const val COLS = 32
        const val ROWS = 42
        const val TAIL = 14
        private const val RAD = (PI / 180).toFloat()

        /** The last one taken, handed from the camera to whoever puts it into a world. */
        @Volatile var latest: Figure? = null

        /** [cut]: the person on a clear ground, found at [x0], [y0] of the photo. */
        fun of(cut: ArrayPix, x0: Int, y0: Int, photoW: Int, photoH: Int, around: FloatArray, arc: Arc? = null, seen: Seen? = null): Figure {
            val w = cut.w
            fun solid(i: Int) = cut.px[i] ushr 24 > 128
            val nearX = photoW / 60
            val least = photoH / 40
            val cutLeft = x0 <= nearX && (0 until cut.h).count { y -> (0..minOf(nearX * 2, w - 1)).any { solid(y * w + it) } } > least
            val cutRight = x0 + w >= photoW - nearX && (0 until cut.h).count { y -> (0..minOf(nearX * 2, w - 1)).any { solid(y * w + w - 1 - it) } } > least
            // The outermost rows of a mask are unsure, so the photo ends a little before its border.
            val end = minOf(cut.h, (photoH * 0.972f).toInt() - y0)
            val tail = seen == null && end > cut.h / 2 && y0 + cut.h >= photoH * 0.975f && (0 until w).count { solid((end - 1) * w + it) } > photoW / 50
            val h = if (tail) end else cut.h
            val more = if (tail) (h * TAIL + ROWS - 1) / ROWS else 0
            val out = ArrayPix(w, h + more)
            System.arraycopy(cut.px, 0, out.px, 0, w * h)
            val wide = photoW * 0.09f
            fun side(x: Int) = (if (cutLeft) smooth(0f, 1f, x / wide) else 1f) * (if (cutRight) smooth(0f, 1f, (w - 1 - x) / wide) else 1f)
            val cutTop = y0 <= photoH / 100
            for (x in 0 until w) {
                val s = side(x)
                for (y in 0 until h) {
                    val k = s * if (cutTop) smooth(0f, 1f, y / (photoH * 0.035f)) else 1f
                    if (k < 1f) fade(out, y * w + x, k)
                }
            }
            if (tail) {
                // Each column goes on in the mean colour of its last bit, calmed sideways so that it shows no threads.
                val sums = Array(4) { FloatArray(w) }
                val from = maxOf(0, h - maxOf(4, photoH / 28))
                for (x in 0 until w) {
                    for (y in from until h) {
                        val p = out.px[y * w + x]
                        val a = (p ushr 24) / 255f
                        sums[3][x] += a
                        for (c in 0..2) sums[c][x] += (p ushr (16 - 8 * c) and 255) * a
                    }
                    for (c in 0..3) sums[c][x] /= (h - from).toFloat()
                }
                val row = sums.map { Plane(w, 1, it).blur(maxOf(1, photoW / 160)).v }
                for (k in 0 until more) {
                    val t = (k + 1f) / more
                    val dark = 1 - 0.35f * t
                    val stay = 1 - smooth(0.4f, 0.95f, t)
                    for (x in 0 until w) {
                        val a = row[3][x]
                        if (a < 0.01f) continue
                        val q = rgb(row[0][x] / a * dark, row[1][x] / a * dark, row[2][x] / a * dark)
                        out.px[(h + k) * w + x] = q and 0xFFFFFF or ((a.coerceAtMost(1f) * stay * 255).toInt() shl 24)
                    }
                }
            }
            return Figure(out, x0, y0, photoW, photoH, tail, tail || (arc == null && (cutLeft || cutRight)), around, arc, seen)
        }

        private fun fade(p: ArrayPix, i: Int, k: Float) {
            p.px[i] = p.px[i] and 0xFFFFFF or (((p.px[i] ushr 24) * k).toInt() shl 24)
        }

        /** Mean colour of [img] where [mask] sees nobody. */
        fun behind(img: ArrayPix, mask: Plane): FloatArray {
            val sum = FloatArray(3)
            var n = 0
            for (y in 0 until img.h step 9) for (x in 0 until img.w step 9) {
                if (mask.at(x, y, img.w, img.h) > 0.1f) continue
                val p = img.px[y * img.w + x]
                for (c in 0..2) sum[c] += (p ushr (16 - 8 * c) and 255).toFloat()
                n++
            }
            return if (n < 50) floatArrayOf(0f, 0f, 0f) else FloatArray(3) { sum[it] / n }
        }

        /** Gains per colour that bring somebody from the light of [from] a part of the way into the light of [to]. */
        fun light(from: FloatArray, to: FloatArray): FloatArray {
            val a = from.average().toFloat()
            val b = to.average().toFloat()
            if (a < 8 || b < 8) return floatArrayOf(1f, 1f, 1f)
            val bright = Math.pow((b / a).toDouble(), 0.35).toFloat().coerceIn(0.84f, 1.14f)
            return FloatArray(3) { bright * Math.pow(((to[it] / b) / (from[it] / a).coerceAtLeast(0.2f)).toDouble(), 0.5).toFloat().coerceIn(0.9f, 1.1f) }
        }
    }
}
