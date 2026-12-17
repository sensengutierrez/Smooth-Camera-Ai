package io.github.sensengutierrez.lumacam

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/** Small quaternion helpers; a quaternion is x, y, z, w and turns camera directions into world directions. */
object Quat {
    fun norm(q: FloatArray): FloatArray {
        val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]).coerceAtLeast(1e-9f)
        return FloatArray(4) { q[it] / n }
    }

    fun times(a: FloatArray, b: FloatArray) = floatArrayOf(
        a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
        a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
        a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
        a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2],
    )

    fun back(q: FloatArray) = floatArrayOf(-q[0], -q[1], -q[2], q[3])

    /** Angle between two attitudes in radians. */
    fun angle(a: FloatArray, b: FloatArray) =
        2 * acos(abs(a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]).coerceAtMost(1f))

    fun slerp(a: FloatArray, b: FloatArray, t: Float): FloatArray {
        var d = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]
        val s = if (d < 0) -1f else 1f
        d = abs(d)
        if (d > 0.9995f) return norm(FloatArray(4) { a[it] + (b[it] * s - a[it]) * t })
        val o = acos(d)
        val ka = sin((1 - t) * o) / sin(o)
        val kb = sin(t * o) / sin(o) * s
        return norm(FloatArray(4) { a[it] * ka + b[it] * kb })
    }

    /** Row-major 3x3. */
    fun matrix(q: FloatArray): FloatArray {
        val (x, y, z, w) = q
        return floatArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
            2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
            2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y),
        )
    }

    /** A turn of [rad] around the axis out of the screen. */
    fun roll(rad: Double) = floatArrayOf(0f, 0f, sin(rad / 2).toFloat(), kotlin.math.cos(rad / 2).toFloat())
}

/**
 * Steadies video: compares where the phone really points with a calm version of that movement, and works out how to
 * shift, tilt and turn every frame to look like the calm one. The picture is enlarged a little so that its edges have
 * room to move.
 */
class Steadier {
    private var calm: FloatArray? = null
    private var last = 0L

    fun reset() {
        calm = null
    }

    /**
     * [phone] is the attitude at the frame's exposure, [held] how the phone is held (Surface rotation), [focal] the
     * focal length in the units of [nx] and [ny], the half width and height of the upright picture. [room] is the part
     * of the picture that remains visible. Returns the row-major matrix that takes an output point to where its colour
     * is in the frame.
     */
    fun frame(phone: FloatArray, time: Long, held: Int, focal: Float, nx: Float, ny: Float, room: Float, calmness: Float): FloatArray {
        // Held sideways, the picture's own axes are turned against the phone's.
        val camera = Quat.norm(Quat.times(phone, Quat.roll(-held * PI / 2)))
        val dt = (time - last) / 1e9f
        last = time
        val before = calm
        if (before == null || dt <= 0f || dt > 0.5f) {
            calm = camera
            return matrix(camera, camera, focal, room)
        }
        // Follow slowly at rest and faster the further the phone has moved on, as in a deliberate pan.
        val limit = ((1 - room) * maxOf(nx, ny) / focal).coerceAtLeast(0.01f)
        val off = Quat.angle(before, camera) / limit
        // A very calm path must still get away from its limit before it hits it.
        val catchUp = if (calmness > 2f) 3 * off * off + 60 * off * off * off * off * off * off else 3 * off * off
        val speed = (1 - exp(-dt / calmness)) * (1 + catchUp)
        val wish = Quat.slerp(before, camera, speed.coerceAtMost(1f))
        // Never show what lies outside the frame.
        var keep = 1f
        var out = matrix(camera, wish, focal, room)
        var now = wish
        while (keep > 0f && !inside(out, nx, ny)) {
            keep -= 0.05f
            now = if (keep <= 0f) camera else Quat.slerp(camera, wish, keep)
            out = matrix(camera, now, focal, room)
        }
        calm = now
        return out
    }

    private fun matrix(camera: FloatArray, calm: FloatArray, f: Float, room: Float): FloatArray {
        val m = Quat.matrix(Quat.norm(Quat.times(Quat.back(camera), calm)))
        val k = room / f
        return floatArrayOf(
            f * m[0] * k, f * m[1] * k, -f * m[2],
            f * m[3] * k, f * m[4] * k, -f * m[5],
            -m[6] * k, -m[7] * k, m[8],
        )
    }

    private fun inside(h: FloatArray, nx: Float, ny: Float): Boolean {
        for (sx in -1..1 step 2) for (sy in -1..1 step 2) {
            val x = sx * nx
            val y = sy * ny
            val w = h[6] * x + h[7] * y + h[8]
            if (w <= 0.05f || abs((h[0] * x + h[1] * y + h[2]) / w) > nx || abs((h[3] * x + h[4] * y + h[5]) / w) > ny) return false
        }
        return true
    }
}
