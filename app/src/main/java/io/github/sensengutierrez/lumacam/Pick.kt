package io.github.sensengutierrez.lumacam

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Adds one thing to a cut-out, or takes one out, from a single tap. The tapped thing spreads out over places that look
 * like the tapped spot, against everything that looks different, and they meet on the edges between them.
 */
object Pick {
    private const val SIZE = 420

    /** [u], [v]: the tap, 0..1. Returns the new cut-out, or null when the tap points at the whole subject or at nothing. */
    fun remove(img: Pix, mask: Plane, u: Float, v: Float) = change(img, mask, u, v, false)
    fun add(img: Pix, mask: Plane, u: Float, v: Float) = change(img, mask, u, v, true)

    private fun change(img: Pix, mask: Plane, u: Float, v: Float, add: Boolean): Plane? {
        val g = Bands.shrink(img, SIZE)
        val w = g.w
        val h = g.h
        val n = w * h
        val old = Plane(w, h, FloatArray(n) { mask.at(it % w, it / w, w, h) })
        val field = BooleanArray(n) { (old.v[it] > 0.5f) != add }
        val tx = (u * w).toInt().coerceIn(0, w - 1)
        val ty = (v * h).toInt().coerceIn(0, h - 1)
        if (!field[ty * w + tx]) return null
        val looks = features(g)
        fun far(i: Int, spot: FloatArray): Float {
            var d = 0f
            for (c in looks.indices) {
                val e = looks[c].v[i] - spot[c]
                d += e * e
            }
            return sqrt(d)
        }
        // What the tapped spot looks like, and how much it varies.
        val r = w / 45
        val patch = ArrayList<Int>()
        for (y in maxOf(0, ty - r)..minOf(h - 1, ty + r)) for (x in maxOf(0, tx - r)..minOf(w - 1, tx + r))
            if (field[y * w + x]) patch += y * w + x
        val spot = FloatArray(looks.size) { c -> patch.map { looks[c].v[it] }.sorted()[patch.size / 2] }
        val loose = patch.map { far(it, spot) }.sorted()[patch.size * 3 / 4].coerceIn(0.02f, 0.08f)
        val other = loose * 2.2f + 0.07f
        // Both spread at once; a step costs more over an edge and, for the tapped thing, over foreign colours.
        val cost = FloatArray(n) { Float.MAX_VALUE }
        val who = ByteArray(n)
        val queue = PriorityQueue<Pair<Float, Int>>(1024, compareBy { it.first })
        fun start(i: Int, side: Byte, c: Float) {
            cost[i] = c
            who[i] = side
            queue += c to i
        }
        for (i in patch) start(i, 1, 0f)
        for (i in 0 until n) if (field[i] && who[i].toInt() == 0 && far(i, spot) > other) start(i, 2, 0.0f)
        while (queue.isNotEmpty()) {
            val (c, i) = queue.poll()!!
            if (c > cost[i]) continue
            val x = i % w
            val y = i / w
            fun go(j: Int) {
                if (!field[j]) return
                var edge = 0f
                for (p in looks) {
                    val e = p.v[i] - p.v[j]
                    edge += e * e
                }
                val step = c + 0.0015f + sqrt(edge) + if (who[i].toInt() == 1) 0.12f * far(j, spot) else 0.02f
                if (step < cost[j]) {
                    cost[j] = step
                    who[j] = who[i]
                    queue += step to j
                }
            }
            if (x > 0) go(i - 1)
            if (x < w - 1) go(i + 1)
            if (y > 0) go(i - w)
            if (y < h - 1) go(i + w)
        }
        val hit = Plane(w, h, FloatArray(n) { if (who[it].toInt() == 1) 1f else 0f }).blur(1)
        val taken = BooleanArray(n) { hit.v[it] > 0.5f && field[it] }
        val size = taken.count { it }
        val whole = field.count { it }
        if (size < n / 2500 || size > whole * 0.75f) return null
        val out = Plane(w, h, FloatArray(n) { if (taken[it]) (if (add) 1f else 0f) else old.v[it] })
        // Crumbs that a removal leaves behind go too.
        return Masks.clean(out.blur(1)) ?: out
    }

    /** Colour without much weight on brightness, and how rough the surface is. */
    private fun features(g: ArrayPix): List<Plane> {
        val n = g.px.size
        val l = FloatArray(n) { luma(g.px[it]) }
        fun colour(f: (Int) -> Float) = Plane(g.w, g.h, FloatArray(n) { f(g.px[it]) }).blur(2)
        val soft = Plane(g.w, g.h, l.clone()).blur(2)
        val rough = Plane(g.w, g.h, FloatArray(n) { abs(l[it] - soft.v[it]) * 3 }).blur(3)
        return listOf(
            Plane(g.w, g.h, FloatArray(n) { soft.v[it] * 0.6f }),
            colour { ((it ushr 16 and 255) - (it ushr 8 and 255)) / 160f },
            colour { ((it ushr 8 and 255) - (it and 255)) / 160f }, rough,
        )
    }

    /** Only the part of a cut-out that lies at (or next to) the point, for several subjects in one picture. */
    fun part(mask: Plane, u: Float, v: Float): Plane? {
        val w = mask.w
        val h = mask.h
        val tx = (u * w).toInt().coerceIn(0, w - 1)
        val ty = (v * h).toInt().coerceIn(0, h - 1)
        val r = maxOf(2, w / 16)
        val from = (0 until w * h).filter { mask.v[it] >= 0.5f && abs(it % w - tx) <= r && abs(it / w - ty) <= r }
            .minByOrNull { val dx = it % w - tx; val dy = it / w - ty; dx * dx + dy * dy } ?: return null
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var end = 0
        var at = 0
        stack[end++] = from
        seen[from] = true
        while (at < end) {
            val i = stack[at++]
            fun go(j: Int) {
                if (!seen[j] && mask.v[j] >= 0.5f) {
                    seen[j] = true
                    stack[end++] = j
                }
            }
            if (i % w > 0) go(i - 1)
            if (i % w < w - 1) go(i + 1)
            if (i >= w) go(i - w)
            if (i < w * (h - 1)) go(i + w)
        }
        val near = Plane(w, h, FloatArray(w * h) { if (seen[it]) 1f else 0f }).blur(maxOf(1, w / 100))
        return Plane(w, h, FloatArray(w * h) { if (near.v[it] > 0.02f) mask.v[it] else 0f })
    }
}
