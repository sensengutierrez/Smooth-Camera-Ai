package io.github.sensengutierrez.lumacam

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * Cuts out a hand or an arm held into the picture. The AI finders were taught whole people and things; of a hand in
 * front of a screen or a shelf they like to keep the screen too. Skin, however, has a colour of its own, which is first
 * guessed and then learned from this very picture.
 */
object Hands {
    /**
     * [subject] without everything that only stands behind the hand, or null when this is not a picture of a hand.
     * Not for pictures with a face: hair and clothes would be lost. [sure] means that something else has recognised a
     * hand; otherwise the person finder has to agree that the skin is a person's, because wood and leather look alike.
     */
    fun only(img: Pix, subject: Plane, person: Plane?, sure: Boolean): Plane? {
        if (!sure && person == null) return null
        val g = Bands.shrink(img, 720)
        val w = g.w
        val h = g.h
        val n = w * h
        val lab = Array(3) { FloatArray(n) }
        for (i in 0 until n) chroma(g.px[i], lab, i)
        val within = BooleanArray(n) { subject.at(it % w, it / w, w, h) > 0.4f }
        // Surely skin, by any light that is not extreme.
        val guess = reachingIn(BooleanArray(n) { within[it] && skin(g.px[it]) }, w, h) ?: return null
        // Leather, wood and walls pass for skin too, but seldom in the same shade as the hand: keep to the commonest one.
        val usual = FloatArray(2) { c -> lab[c].filterIndexed { i, _ -> guess[i] }.sorted().let { it[it.size / 2] } }
        var arm = reachingIn(BooleanArray(n) { i ->
            guess[i] && lab[0][i] - usual[0] in -0.42f..1.3f && abs(lab[1][i] - usual[1]) < 1f
        }, w, h) ?: return null
        if (arm.count { it } < n * 0.04f) return null
        // Somebody in clothes is more than skin.
        if (person != null) {
            var all = 0
            var bare = 0
            for (i in 0 until n) if (person.at(i % w, i / w, w, h) > 0.6f) {
                all++
                if (arm[i]) bare++
            }
            if (all > n * 0.03f && bare < all * 0.6f || !sure && bare < n * 0.03f) return null
        }
        var p = FloatArray(n)
        repeat(3) { round ->
            p = learn(lab, arm, w, h)
            // A thumb in its own shade differs from the rest, but still has the colour of skin.
            for (i in 0 until n) if (within[i] && vivid(g.px[i]) && lab[0][i] > usual[0] - 0.3f) p[i] = 1 / (1 + exp(ln((1 - p[i]).coerceAtLeast(1e-6f) / p[i].coerceAtLeast(1e-6f)) - 14f))
            // Skin continues where skin is; the same colour elsewhere in the room is something else.
            val near = Plane(w, h, FloatArray(n) { if (arm[it]) 1f else 0f }).blur(maxOf(2, w / if (round == 0) 25 else 50))
            val calm = Plane(w, h, p.clone()).blur(1)
            arm = reachingIn(BooleanArray(n) { near.v[it] > 0.01f && calm.v[it] > 0.5f }, w, h) ?: return null
            arm = filled(arm, w, h)
        }
        val size = arm.count { it }
        if (size < n * 0.04f || size > n * 0.75f) return null
        // Thin hairs of background that share the colour go, then the outline is left a little open for Matte.
        val body = Plane(w, h, FloatArray(n) { if (arm[it]) 1f else 0f }).blur(maxOf(1, w / 240))
        val solid = reachingIn(BooleanArray(n) { body.v[it] > 0.5f }, w, h) ?: return null
        keepHeld(solid, within, g, w, h)
        return Plane(w, h, FloatArray(n) { if (solid[it]) 1f else 0f }).blur(maxOf(1, w / 180))
    }

    /**
     * Adds back what the hand holds. A held thing is joined to the hand in one place and ends inside the picture; a
     * screen or wall behind it runs along the whole hand or out of the picture.
     */
    private fun keepHeld(arm: BooleanArray, within: BooleanArray, g: ArrayPix, w: Int, h: Int) {
        val n = w * h
        val wide = Plane(w, h, FloatArray(n) { if (arm[it]) 1f else 0f }).blur(2)
        val size = arm.count { it }
        var rim = 0
        for (i in 0 until n) if (!arm[i] && wide.v[i] > 0.2f) rim++
        for (part in parts(BooleanArray(n) { within[it] && !arm[it] && wide.v[it] < 0.9f }, w, h)) {
            if (part.size < size * 0.12f || part.size > size * 0.9f) continue
            var touch = 0
            var edge = 0
            for (i in part) {
                if (wide.v[i] > 0.2f) touch++
                if (i % w == 0 || i % w == w - 1 || i < w || i >= n - w) edge++
            }
            if (touch > 3 && touch < rim * 0.22f && edge < 4) for (i in part) arm[i] = true
        }
    }

    private fun skin(p: Int): Boolean {
        val r = p ushr 16 and 255
        val g = p ushr 8 and 255
        val b = p and 255
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        if (mx < 70 || r != mx || mx == mn) return false
        val sat = (mx - mn).toFloat() / mx
        val hue = 60f * (g - b) / (mx - mn)
        return hue in -8f..36f && sat in 0.30f..0.78f
    }

    /** Skin that no pale wall could be mistaken for. */
    private fun vivid(p: Int): Boolean {
        val r = p ushr 16 and 255
        return skin(p) && r - (p and 255) > r * 0.4f
    }

    private fun chroma(p: Int, out: Array<FloatArray>, i: Int) {
        val r = ln((p ushr 16 and 255) + 12f)
        val g = ln((p ushr 8 and 255) + 12f)
        val b = ln((p and 255) + 12f)
        // Ratios of colours stay the same in shade; brightness counts for little.
        out[0][i] = (r - g) * 4
        out[1][i] = (g - b) * 4
        out[2][i] = (r + g + b) / 3 * 0.5f
    }

    /** Probability of skin for every pixel, from what is inside and outside of [arm]: one colour table near each place. */
    private fun learn(lab: Array<FloatArray>, arm: BooleanArray, w: Int, h: Int): FloatArray {
        val n = w * h
        // Skin changes slowly along an arm, so each place compares itself with the skin average around it.
        val on = Plane(w, h, FloatArray(n) { if (arm[it]) 1f else 1e-4f })
        val reach = w / 7
        val mean = Array(3) { c -> Plane(w, h, FloatArray(n) { on.v[it] * lab[c][it] }).blur(reach) }
        val weight = Plane(w, h, on.v.clone()).blur(reach)
        // How much skin varies, judged by its calmer part: tattoos, nails and mistakes must not widen the search.
        val spread = FloatArray(3) { c ->
            val far = ArrayList<Float>()
            for (i in 0 until n step 3) if (arm[i]) far += abs(lab[c][i] - mean[c].v[i] / weight.v[i])
            far.sort()
            val half = if (far.isEmpty()) 0f else far[far.size / 2] * 1.6f
            half * half + if (c == 2) 0.02f else 0.004f
        }
        return FloatArray(n) { i ->
            var d = 0f
            for (c in 0..2) {
                val e = lab[c][i] - mean[c].v[i] / weight.v[i]
                d += e * e / spread[c]
            }
            1 / (1 + exp((d - 15f) * 0.5f))
        }
    }

    /** The largest connected part that comes in over the edge of the picture, or null. */
    private fun reachingIn(m: BooleanArray, w: Int, h: Int): BooleanArray? {
        val best = parts(m, w, h).filter { part -> part.count { it % w < 3 || it % w >= w - 3 || it < 3 * w || it >= w * (h - 3) } > w / 20 }
            .maxByOrNull { it.size } ?: return null
        return BooleanArray(m.size).also { for (i in best) it[i] = true }
    }

    /** Closes holes such as nails, rings and tattoos. The gaps between fingers are larger or open. */
    private fun filled(m: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = m.clone()
        val most = m.count { it } * 0.035f
        for (part in parts(BooleanArray(m.size) { !m[it] }, w, h)) if (part.size < most &&
            part.none { it % w == 0 || it % w == w - 1 || it < w || it >= w * (h - 1) }) for (i in part) out[i] = true
        return out
    }

    private fun parts(m: BooleanArray, w: Int, h: Int): List<IntArray> {
        val seen = BooleanArray(m.size)
        val stack = IntArray(m.size)
        val out = ArrayList<IntArray>()
        for (start in m.indices) {
            if (!m[start] || seen[start]) continue
            // The stack doubles as the member list: what was taken stays below the reading position.
            var end = 0
            var at = 0
            stack[end++] = start
            seen[start] = true
            while (at < end) {
                val i = stack[at++]
                val x = i % w
                fun visit(j: Int) {
                    if (m[j] && !seen[j]) {
                        seen[j] = true
                        stack[end++] = j
                    }
                }
                if (x > 0) visit(i - 1)
                if (x < w - 1) visit(i + 1)
                if (i >= w) visit(i - w)
                if (i < w * (h - 1)) visit(i + w)
            }
            out += stack.copyOf(end)
        }
        return out
    }
}
