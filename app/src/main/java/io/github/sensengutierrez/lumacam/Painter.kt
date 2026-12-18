package io.github.sensengutierrez.lumacam

import android.graphics.Bitmap

/** [Art] on bitmaps. Drawings need no more than a few million pixels, and more would not fit in memory. */
object Painter {
    const val LONGEST = 2400

    /** A new bitmap with [art] drawn; [subject] for the AI ones, found here when null. */
    fun paint(src: Bitmap, art: Art, subject: Plane? = null): Bitmap {
        val k = minOf(1f, LONGEST.toFloat() / maxOf(src.width, src.height))
        val w = (src.width * k).toInt().coerceAtLeast(1)
        val h = (src.height * k).toInt().coerceAtLeast(1)
        val small = if (k < 1f) Bitmap.createScaledBitmap(src, w, h, true) else src.copy(Bitmap.Config.ARGB_8888, true)
        val mask = if (!art.ai) null else subject ?: Ai.subject(small)
        val pix = ArrayPix(w, h)
        small.getPixels(pix.px, 0, w, 0, 0, w, h)
        Art.apply(pix, art, mask)
        small.setPixels(pix.px, 0, w, 0, 0, w, h)
        return small
    }
}
