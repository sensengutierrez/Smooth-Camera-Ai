package io.github.sensengutierrez.lumacam

import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Repairs for a lens the phone does not look after itself: the ultrawide that its maker hides from other apps comes
 * without correction of its black corners, and with colours that differ from the main lens.
 * [red], [green] and [blue] bring the colours in line; [crop] is the part of the picture that is kept.
 */
class LensFix(val red: Float = 1f, val green: Float = 1f, val blue: Float = 1f, val crop: Float = CROP) {
    /** Brightens the outer parts and corrects colour. Works in place. */
    fun repair(img: Pix) {
        val w = img.w
        val h = img.h
        val diag = diagonal(w.toFloat(), h.toFloat())
        Bands.run(h, 32, { IntArray(w * 32) }) { buf, y0, rows ->
            img.read(y0, rows, buf)
            for (i in 0 until rows * w) {
                val k = lift(hypot(i % w + 0.5f - w / 2f, y0 + i / w + 0.5f - h / 2f) / diag)
                val p = buf[i]
                buf[i] = rgb((p ushr 16 and 255) * k * red, (p ushr 8 and 255) * k * green, (p and 255) * k * blue)
            }
            img.write(y0, rows, buf)
        }
    }

    companion object {
        /** Cuts off what is fully black; nothing can be brought back there. */
        const val CROP = 0.9f

        /** Half the diagonal of the whole 4:3 sensor, in the units of a picture cut from it. */
        fun diagonal(w: Float, h: Float): Float {
            val long = maxOf(w, h) / 2
            val short = minOf(w, h) / 2
            return if (short / long <= 0.75f) long * 1.25f else short / 0.75f * 1.25f
        }

        /** Gain at [r], 0 in the middle and 1 in the corner of the sensor. The shader has the same formula. */
        fun lift(r: Float) = 1f + 0.75f * smooth(0.6f, 0.97f, r)

        /**
         * Colour gains that make [wide] look like [main]: both are average red, green and blue of the same view.
         * Brightness is left alone. Null when the two are too dark, too bright or too different to be the same view.
         */
        fun match(main: FloatArray, wide: FloatArray): FloatArray? {
            if (main.any { it !in 0.08f..0.92f } || wide.any { it !in 0.08f..0.92f }) return null
            val r = main[0] / main[1] / (wide[0] / wide[1])
            val b = main[2] / main[1] / (wide[2] / wide[1])
            if (r !in 0.65f..1.55f || b !in 0.65f..1.55f) return null
            val cr = r.coerceIn(0.88f, 1.14f)
            val cb = b.coerceIn(0.88f, 1.14f)
            val even = 0.3f * cr + 0.59f + 0.11f * cb
            return floatArrayOf(cr / even, 1 / even, cb / even)
        }

        fun cut(w: Int, crop: Float) = (w * crop / 4).roundToInt() * 4
    }
}
