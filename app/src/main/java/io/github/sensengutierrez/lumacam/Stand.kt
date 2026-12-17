package io.github.sensengutierrez.lumacam

/** How a person stands in the picture; all numbers 0..1 from the top left. */
class Stand(val left: Float, val top: Float, val right: Float, val bottom: Float, val cropped: Boolean) {
    companion object {
        const val GOOD = "Good! Stay there"

        /** Reads it off a mask of the person, or null when there is nobody worth mentioning. */
        fun of(mask: Plane): Stand? {
            val w = mask.w
            val h = mask.h
            val rows = IntArray(h)
            val cols = IntArray(w)
            for (i in mask.v.indices) if (mask.v[i] > 0.5f) {
                rows[i / w]++
                cols[i % w]++
            }
            // A few stray pixels are nobody.
            val inRow = maxOf(2, w / 60)
            val inCol = maxOf(2, h / 60)
            val top = rows.indexOfFirst { it >= inRow }
            val bottom = rows.indexOfLast { it >= inRow }
            val left = cols.indexOfFirst { it >= inCol }
            val right = cols.indexOfLast { it >= inCol }
            if (top < 0 || left < 0 || bottom - top < h / 20) return null
            return Stand(left / w.toFloat(), top / h.toFloat(), (right + 1f) / w, (bottom + 1f) / h, cropped = bottom >= h - 1 - h / 60)
        }

        /** What somebody who wants all of themselves in the picture should do. */
        fun advice(s: Stand?): String = when {
            s == null -> "Step into the picture"
            s.cropped -> "Step back until your feet show"
            s.top < 0.02f -> "Step back a little"
            s.left < 0.01f || s.right > 0.99f -> "Move to the middle"
            s.bottom - s.top < 0.3f -> "Come a little closer"
            else -> GOOD
        }
    }
}
