package io.github.sensengutierrez.lumacam

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A short film made from a whole world, the way 360 cameras show theirs: it starts as the little planet of the photo,
 * spins, flies down to eye level, looks around and rises into the tunnel.
 *
 * Every frame is the view of a camera at the middle of the world. [Shot.d] says how it draws: 0 like an ordinary lens,
 * 1 like the little planet (stereographic), with everything between, so one view turns smoothly into the other.
 */
object WorldMovie {
    const val FPS = 30
    const val SECONDS = 8f
    val frames get() = (SECONDS * FPS).toInt()

    /** Where the camera looks. Angles in degrees: [pitch] -90 straight down, 90 straight up. [zoom] grows the picture. */
    class Shot(val yaw: Float, val pitch: Float, val d: Float, val zoom: Float)

    private class Key(val t: Float, val pitch: Float, val d: Float, val zoom: Float)

    // The little planet (zoom 0.25 matches the photo), then eye level, then the tunnel (0.41 matches its photo).
    private val KEYS = listOf(
        Key(0f, -90f, 1f, 0.25f),
        Key(2.2f, -90f, 1f, 0.22f),
        Key(4.4f, 2f, 0.3f, 0.8f),
        Key(5.8f, 6f, 0.3f, 0.8f),
        Key(8f, 90f, 1f, 0.41f),
    )

    /** The camera at [t] seconds, starting where the photo looks ([front], in radians as the sweep keeps it). */
    fun shot(t: Float, front: Float): Shot {
        val k = KEYS.indexOfLast { it.t <= t }.coerceIn(0, KEYS.size - 2)
        val a = KEYS[k]
        val b = KEYS[k + 1]
        val s = smooth(0f, 1f, (t - a.t) / (b.t - a.t))
        // It turns at an even pace the whole time, a little more than once round.
        val yaw = Math.toDegrees(front.toDouble()).toFloat() + t / SECONDS * 400f
        return Shot(yaw, a.pitch + (b.pitch - a.pitch) * s, a.d + (b.d - a.d) * s, a.zoom * (b.zoom / a.zoom).toDouble().pow(s.toDouble()).toFloat())
    }

    private fun Double.pow(e: Double) = Math.pow(this, e)

    /** Draws [shot] of the world [pano] into [dst]. */
    fun draw(pano: ArrayPix, shot: Shot, dst: Pix) {
        val w = dst.w
        val h = dst.h
        val half = minOf(w, h) / 2f
        val yaw = Math.toRadians(shot.yaw.toDouble())
        val pitch = Math.toRadians(shot.pitch.toDouble())
        val sy = sin(yaw).toFloat()
        val cy = cos(yaw).toFloat()
        val sp = sin(pitch).toFloat()
        val cp = cos(pitch).toFloat()
        // Forward, up and right in the world: x east, y north, z up.
        val f = floatArrayOf(sy * cp, cy * cp, sp)
        val u = floatArrayOf(-sy * sp, -cy * sp, cp)
        val r = floatArrayOf(f[1] * u[2] - f[2] * u[1], f[2] * u[0] - f[0] * u[2], f[0] * u[1] - f[1] * u[0])
        val d = shot.d
        val t = 1 + d
        val turn = (2 * PI).toFloat()
        Bands.run(h, 16, { IntArray(w * 16) }) { buf, y0, rows ->
            for (j in 0 until rows) for (x in 0 until w) {
                val px = (x + 0.5f - w / 2f) / half / shot.zoom
                val py = -(y0 + j + 0.5f - h / 2f) / half / shot.zoom
                val a = (px * px + py * py) / (t * t)
                val z = (-a * d + sqrt(1 + a * (1 - d * d))) / (a + 1)
                val k = (d + z) / t
                val lx = px * k
                val ly = py * k
                val dx = r[0] * lx + u[0] * ly + f[0] * z
                val dy = r[1] * lx + u[1] * ly + f[1] * z
                val dz = (r[2] * lx + u[2] * ly + f[2] * z).coerceIn(-1f, 1f)
                val v = acos(dz) / PI.toFloat()
                val az = atan2(dx, dy)
                buf[j * w + x] = sample(pano, az / turn - kotlin.math.floor(az / turn), v)
            }
            dst.write(y0, rows, buf)
        }
    }

    private fun sample(s: ArrayPix, u: Float, v: Float): Int {
        val x = u * s.w - 0.5f
        val y = (v * s.h - 0.5f).coerceIn(0f, s.h - 1.001f)
        val x0 = Math.floorMod(kotlin.math.floor(x).toInt(), s.w)
        val x1 = (x0 + 1) % s.w
        val ax = x - kotlin.math.floor(x)
        val i = y.toInt() * s.w
        val ay = y - y.toInt()
        fun mix(p: Int, q: Int, k: Float) = rgb(
            (p ushr 16 and 255) + ((q ushr 16 and 255) - (p ushr 16 and 255)) * k,
            (p ushr 8 and 255) + ((q ushr 8 and 255) - (p ushr 8 and 255)) * k,
            (p and 255) + ((q and 255) - (p and 255)) * k,
        )
        return mix(mix(s.px[i + x0], s.px[i + x1], ax), mix(s.px[i + s.w + x0], s.px[i + s.w + x1], ax), ay)
    }
}
