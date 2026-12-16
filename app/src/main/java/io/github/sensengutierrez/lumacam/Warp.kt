package io.github.sensengutierrez.lumacam

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.tan

enum class Fx(val title: String) { NONE("None"), FISHEYE("Fisheye"), PLANET("Planet"), ACTION("Action"), TUNNEL("Tunnel") }

/**
 * The lens effects. LutProcessor's shader contains the same formulas, so a photo matches its preview.
 * [zoomOut] runs from 0 (effect fills the frame) to 1 (the whole circle or planet is visible).
 */
class Warp(private val fx: Fx, private val zoomOut: Float, w: Int, h: Int, private val spin: Float = 0f, private val stretch: Float = 1f, curve: Float = 0.6f) {
    private val nx = w.toFloat() / minOf(w, h)
    private val ny = h.toFloat() / minOf(w, h)
    private val action = fx == Fx.ACTION
    private val bend = bend(fx, curve)
    private val tunnel = fx == Fx.TUNNEL
    private val rim = if (action) hypot(nx, ny) else hypot(nx, ny) + (1f - hypot(nx, ny)) * zoomOut
    private val tall = (1 + 0.45f * (ny / nx - 1)).coerceIn(1f, 1.35f)
    private val planet = globe(fx, zoomOut)

    /**
     * Maps an output position (0..1, origin top left) to a source position in out[0], out[1]. out[2] says how much of
     * the left-right mirrored position to mix in, which hides the planet's seam, and out[3] how bright the spot is.
     * False means outside the picture.
     */
    fun map(u: Float, v: Float, out: FloatArray): Boolean {
        val x = (u - 0.5f) * 2 * nx
        val y = (v - 0.5f) * 2 * ny
        val r = hypot(x, y)
        out[2] = 0f
        out[3] = 1f
        when (fx) {
            Fx.NONE -> {
                out[0] = squeeze(u)
                out[1] = squeeze(v)
            }
            // Action is the same bend, but light and always filling the frame, as on an action camera.
            Fx.FISHEYE, Fx.ACTION -> {
                val a = r / rim
                if (a > 1f) return false
                out[3] = 1 - shade(fx, zoomOut) * smooth(0.86f, 1f, a)
                val k = if (r < 1e-5f) bend / tan(bend) else tan(a * bend) / tan(bend) / a
                out[0] = x * k / (2 * nx) + 0.5f
                out[1] = y * k / (2 * ny) + 0.5f
            }
            Fx.PLANET, Fx.TUNNEL -> {
                // Stereographic "little planet": the bottom of the picture is the ground in the middle.
                var t = (atan2(x, if (tunnel) y else -y) + spin) / PI.toFloat()
                t -= 2 * kotlin.math.floor((t + 1) / 2)
                // The scene stands on the upper half. The lower half is only its side edges, folded back and stretched,
                // so a person in the middle appears once.
                val a = abs(t)
                val side = if (a <= 0.5f) a else 0.5f - (a - 0.5f) * 0.3f
                out[0] = 0.5f + if (t < 0) -side else side
                // The tunnel is the planet turned inside out: sky in the middle, ground all around.
                val v = 2f / PI.toFloat() * atan(r / planet) / tall
                out[1] = if (tunnel) v else 1f - v
                out[2] = 0.5f * smooth(0.72f, 1f, a)
            }
        }
        return out[0] in 0f..1f && out[1] in 0f..1f
    }

    /**
     * The 0.5x look: the middle shrinks by [stretch] while the edges stay where the lens ends, like the stretched
     * corners of a wider lens. Each axis on its own, so level and upright lines stay straight.
     */
    private fun squeeze(t: Float): Float {
        val q = t * 2 - 1
        return q * (stretch - (stretch - 1) * q * q) * 0.5f + 0.5f
    }

    companion object {
        /** Strength of the fisheye bulge; [curve] is 0..1. */
        fun bend(fx: Fx, curve: Float) = if (fx == Fx.ACTION) 0.65f else 0.75f + 0.62f * curve

        /** Darkness of the fisheye's rim; none when the picture fills the frame. */
        fun shade(fx: Fx, zoomOut: Float) = if (fx == Fx.FISHEYE) smooth(0f, 0.3f, zoomOut) else 0f

        /** Size of the planet, or of the opening of the tunnel. */
        fun globe(fx: Fx, zoomOut: Float) = if (fx == Fx.TUNNEL) 0.85f - 0.35f * zoomOut else 0.95f - 0.6f * zoomOut

        /** [src] must hold the whole picture, because any output row can need any input row. */
        fun apply(src: ArrayPix, dst: Pix, fx: Fx, zoomOut: Float, spin: Float, stretch: Float = 1f, curve: Float = 0.6f) {
            val w = src.w
            val h = src.h
            val warp = Warp(fx, zoomOut, w, h, spin, stretch, curve)
            Bands.run(h, 16, { IntArray(w * 16) }) { buf, y0, rows ->
                val at = FloatArray(4)
                val acc = FloatArray(3)
                for (y in 0 until rows) for (x in 0 until w) {
                    acc.fill(0f)
                    // Four samples per pixel keep the squeezed outer parts from shimmering.
                    for (s in 0..3) {
                        val ox = if (s and 1 == 0) 0.25f else 0.75f
                        val oy = if (s and 2 == 0) 0.25f else 0.75f
                        if (!warp.map((x + ox) / w, (y0 + y + oy) / h, at)) continue
                        sample(src, at[0], at[1], (1 - at[2]) * at[3] / 4, acc)
                        if (at[2] > 0f) sample(src, 1 - at[0], at[1], at[2] * at[3] / 4, acc)
                    }
                    buf[y * w + x] = rgb(acc[0], acc[1], acc[2])
                }
                dst.write(y0, rows, buf)
            }
        }

        private fun sample(src: ArrayPix, u: Float, v: Float, k: Float, acc: FloatArray) {
            val w = src.w
            val sx = (u * w - 0.5f).coerceIn(0f, w - 1.001f)
            val sy = (v * src.h - 0.5f).coerceIn(0f, src.h - 1.001f)
            val xi = sx.toInt()
            val yi = sy.toInt()
            val ax = sx - xi
            val ay = sy - yi
            val i = yi * w + xi
            add(src.px[i], (1 - ax) * (1 - ay) * k, acc)
            add(src.px[i + 1], ax * (1 - ay) * k, acc)
            add(src.px[i + w], (1 - ax) * ay * k, acc)
            add(src.px[i + w + 1], ax * ay * k, acc)
        }

        private fun add(p: Int, k: Float, acc: FloatArray) {
            acc[0] += (p ushr 16 and 255) * k
            acc[1] += (p ushr 8 and 255) * k
            acc[2] += (p and 255) * k
        }
    }
}
