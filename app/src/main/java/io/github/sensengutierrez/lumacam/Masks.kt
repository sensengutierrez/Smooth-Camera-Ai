package io.github.sensengutierrez.lumacam

import kotlin.math.hypot

/**
 * A mask that snaps to the edges of the full-size picture. It is worked out small and stored as "a * brightness + b",
 * so that evaluating it with the sharp picture's brightness gives a sharp outline (a fast guided filter).
 */
class EdgeMask(private val a: Plane, private val b: Plane) {
    fun at(x: Int, y: Int, w: Int, h: Int, luma: Float) = (a.at(x, y, w, h) * luma + b.at(x, y, w, h)).coerceIn(0f, 1f)

    companion object {
        /** [value] and [guide] must have the same size. Smaller [eps] follows finer edges. */
        fun fit(value: Plane, guide: Plane, radius: Int, eps: Float): EdgeMask {
            val w = value.w
            val h = value.h
            fun plane(f: (Int) -> Float) = Plane(w, h, FloatArray(w * h) { f(it) }).blur(radius)
            val mi = plane { guide.v[it] }
            val mp = plane { value.v[it] }
            val ii = plane { guide.v[it] * guide.v[it] }
            val ip = plane { guide.v[it] * value.v[it] }
            val a = Plane(w, h, FloatArray(w * h) { (ip.v[it] - mi.v[it] * mp.v[it]) / (ii.v[it] - mi.v[it] * mi.v[it] + eps) })
            val b = Plane(w, h, FloatArray(w * h) { mp.v[it] - a.v[it] * mi.v[it] })
            return EdgeMask(a.blur(radius), b.blur(radius))
        }

        fun lumaOf(p: ArrayPix) = Plane(p.w, p.h, FloatArray(p.px.size) { luma(p.px[it]) })
    }
}

object Masks {
    /**
     * Makes a raw AI mask fit for use: drops stray islands and fills pinholes. Returns null when the AI was clearly
     * guessing - a tiny subject, or one that is mostly "maybe" - because a wrong cut-out looks worse than none.
     */
    fun clean(raw: Plane): Plane? {
        val n = raw.v.size
        val group = IntArray(n)
        val sizes = ArrayList<Int>().apply { add(0) }
        val stack = IntArray(n)
        for (start in 0 until n) {
            if (group[start] != 0 || raw.v[start] < 0.5f) continue
            val id = sizes.size
            var top = 0
            var size = 0
            stack[top++] = start
            group[start] = id
            while (top > 0) {
                val i = stack[--top]
                size++
                val x = i % raw.w
                val y = i / raw.w
                fun visit(j: Int) {
                    if (group[j] == 0 && raw.v[j] >= 0.5f) {
                        group[j] = id
                        stack[top++] = j
                    }
                }
                if (x > 0) visit(i - 1)
                if (x < raw.w - 1) visit(i + 1)
                if (y > 0) visit(i - raw.w)
                if (y < raw.h - 1) visit(i + raw.w)
            }
            sizes += size
        }
        val largest = sizes.maxOrNull() ?: 0
        if (largest < n * 0.03f) return null
        var sure = 0
        var unsure = 0
        for (v in raw.v) {
            if (v > 0.85f) sure++ else if (v > 0.15f) unsure++
        }
        if (unsure > sure * 0.7f) return null
        // Islands fade out with their soft rims, so blur the decision a little.
        val keep = Plane(raw.w, raw.h, FloatArray(n) { if (group[it] != 0 && sizes[group[it]] >= largest * 0.15f) 1f else 0f })
        val near = Plane(raw.w, raw.h, keep.v.clone()).blur(maxOf(1, raw.w / 100))
        return Plane(raw.w, raw.h, FloatArray(n) { if (near.v[it] > 0.02f) raw.v[it] else 0f })
    }

    /**
     * Joins two finders' answers: what the second one adds must touch the first one's subject. Small gaps that the
     * subject fully surrounds are closed, since they are nearly always a part of it that the AI missed.
     */
    fun join(main: Plane, extra: Plane?): Plane {
        val w = main.w
        val h = main.h
        val v = FloatArray(w * h) { maxOf(main.v[it], extra?.at(it % w, it / w, w, h) ?: 0f) }
        val both = clean(Plane(w, h, v)) ?: main
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        for (start in v.indices) {
            if (seen[start] || both.v[start] >= 0.5f) continue
            var top = 0
            var open = false
            val members = ArrayList<Int>()
            stack[top++] = start
            seen[start] = true
            while (top > 0) {
                val i = stack[--top]
                members += i
                val x = i % w
                val y = i / w
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) open = true
                for ((dx, dy) in SIDES) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    val j = ny * w + nx
                    if (!seen[j] && both.v[j] < 0.5f) {
                        seen[j] = true
                        stack[top++] = j
                    }
                }
            }
            if (!open && members.size < v.size * 0.02f) for (i in members) both.v[i] = 1f
        }
        return both
    }

    private val SIDES = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

    /** 1 around ([fx], [fy]), fading out: the portrait blur that needs no AI. Positions and [size] are 0..1. */
    fun focus(fx: Float, fy: Float, size: Float, u: Float, v: Float, aspect: Float): Float {
        // Distances in units of the shorter side, so the spot stays round.
        val dx = (u - fx) * maxOf(aspect, 1f)
        val dy = (v - fy) * maxOf(1f / aspect, 1f)
        val r = 0.12f + 0.5f * size
        return 1 - smooth(r * 0.75f, r * 1.7f, hypot(dx, dy))
    }
}
