package io.github.sensengutierrez.lumacam

import kotlin.math.sin

/** A tiny landscape with the colours looks change most: sky, leaves, a red roof, skin and a wall. */
object SampleScene {
    fun draw(n: Int): ArrayPix {
        val out = ArrayPix(n, n)
        for (y in 0 until n) for (x in 0 until n) {
            val u = x / (n - 1f)
            val v = y / (n - 1f)
            val hill = 0.5f + 0.05f * sin(u * 7f)
            val roof = 0.62f + 0.22f * u
            val c = when {
                v > roof && u < 0.75f -> if (v > roof + 0.2f) triple(190, 182, 170, 1f - 0.2f * u)
                else triple(172, 62, 48, 1f - 0.25f * ((x / 4) % 2))
                v > hill -> triple(70, 128, 52, 0.75f + 0.35f * sin(u * 40f + v * 31f) * 0.5f + 0.15f * (1 - v))
                else -> {
                    val cloud = smooth(0.35f, 0.9f, 0.5f + 0.5f * sin(u * 5f + v * 14f)) * 0.5f
                    val k = v / hill
                    triple(
                        (70 + 120 * k + (235 - 70 - 120 * k) * cloud).toInt(),
                        (140 + 70 * k + (238 - 140 - 70 * k) * cloud).toInt(),
                        (225 + 15 * k).toInt(), 1f,
                    )
                }
            }
            out.px[y * n + x] = c
        }
        return out
    }

    private fun triple(r: Int, g: Int, b: Int, k: Float) = rgb(r * k, g * k, b * k)
}
