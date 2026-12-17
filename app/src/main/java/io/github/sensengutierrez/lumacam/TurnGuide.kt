package io.github.sensengutierrez.lumacam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Shows how to make a world or a panorama. Before the start: the steps, a moving picture of them, and what is still
 * wrong with the way the phone is held. During the turn: a ring of what has been seen, and where to turn next.
 * Touches go through to the picture.
 */
class TurnGuide(context: Context) : View(context) {
    /** Distance from the lower edge of the picture, in pixels. */
    var raised = 0
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    /** Reads the guide aloud. */
    var voice: Voice? = null
    /** The turn starts by itself once the phone is held well. */
    var auto = false

    /** Since when the phone has been held well, or 0. */
    var goodSince = 0L
        private set
    private var begunTurn = 0L
    private var half = false

    private enum class Step { NONE, READY, TURN }

    private var step = Step.NONE
    private var flat = false
    private var say = ""
    private var good = false
    private var up = 0 // -1 arrow down, 1 arrow up
    private var go: WorldShot.Progress? = null
    private var way = 1
    private var upDown = false

    /** Degrees the writing is turned by when a panorama is taken with the phone held across. */
    private var turn = 0
    private var wide = 0
    private var tall = 0
    private var lastAz = 0f
    private var travel = 0f

    private val d = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PAPER }
    private val bold = Typeface.create("sans-serif-medium", Typeface.BOLD)
    private val plain = Typeface.create("sans-serif", Typeface.NORMAL)
    private val box = RectF()

    fun prepare(panorama: Boolean, tilt: Tilt) {
        val was = "$step$say"
        step = Step.READY
        flat = panorama
        go = null
        travel = 0f
        val lean = tilt.up
        val low = if (flat) -35f else -12f
        val high = if (flat) 35f else 14f
        if (lean != null) turn = if (flat) Math.round(lean / 90) * 90 else 0
        val off = if (flat) tilt.lean else lean
        up = 0
        good = false
        say = when {
            tilt.down > high -> { up = 1; "Raise the phone" }
            tilt.down < low -> { up = -1; if (flat) "Tilt the phone down a little" else "Lower the phone" }
            !flat && lean != null && abs(lean) > 45 -> "Hold the phone upright, not sideways"
            off != null && abs(off) > 10 -> "Hold the phone straight"
            else -> { good = true; if (auto) "Good! Starting…" else "Good! Press the button" }
        }
        if (!good) goodSince = 0L else if (goodSince == 0L) goodSince = SystemClock.elapsedRealtime()
        if (was != "$step$say") invalidate()
        voice?.status(say, if (good) 60_000 else 12_000)
    }

    fun turning(p: WorldShot.Progress, panorama: Boolean) {
        if (step != Step.TURN) {
            lastAz = p.az
            travel = 0f
            way = 1
            half = false
            begunTurn = SystemClock.elapsedRealtime()
            voice?.tell(if (panorama) "Turn slowly, then press again to finish." else "Walk slowly around the phone. Keep the phone in one place.")
        }
        step = Step.TURN
        flat = panorama
        go = p
        upDown = p.upDown
        var move = p.az - lastAz
        if (move > PI) move -= (2 * PI).toFloat()
        if (move < -PI) move += (2 * PI).toFloat()
        lastAz = p.az
        travel = travel * 0.85f + move
        if (abs(travel) > 0.03f) way = if (travel > 0) 1 else -1
        if (p.stage > 0) {
            good = false
            say = if (p.stage == 1) "Now point straight up" else if (p.stage == 2) "Now point straight down" else "Done!"
            val there = if (p.stage == 1) p.elevation > 71 else p.elevation < -68
            if (there) { good = true; say = "Hold still…" }
            voice?.status(say, 5000)
            invalidate()
            return
        }
        val n = p.slices.size
        val have = p.slices.count { it }
        val here = Math.floorMod((p.az / (2 * PI) * n).toInt(), n)
        // The nearest gap, ahead or behind.
        val ahead = (0 until n).firstOrNull { !p.slices[Math.floorMod(here + way * it, n)] } ?: 0
        val behind = (0 until n).firstOrNull { !p.slices[Math.floorMod(here - way * it, n)] } ?: 0
        val turnBack = !flat && ahead > n / 3 && behind < ahead / 2
        if (turnBack) way = -way
        up = 0
        good = false
        say = when {
            upDown && abs(p.above) > 9 -> "Stay in line"
            p.above < -9 -> { up = 1; "Raise the phone" }
            p.above > 9 -> { up = -1; "Lower the phone" }
            p.fast -> "Slower, slower…"
            flat -> { good = true; "Keep turning · press to finish" }
            turnBack -> "Missed a spot, go back"
            ahead > 2 && have > n / 2 -> "Go on to the gap in the ring"
            have > n * 0.85 -> { good = true; "Almost there!" }
            else -> { good = true; if (way > 0) "Turn slowly to the right" else "Turn slowly to the left" }
        }
        // First the long sentence, then only what matters.
        if (SystemClock.elapsedRealtime() - begunTurn > 5000) {
            if (!flat && !half && have >= n / 2) {
                half = true
                voice?.tell("Halfway there. Keep going.")
            } else voice?.status(say, if (good) 20_000 else if (up != 0 || p.fast) 4500 else 9000)
        }
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        wide = width
        tall = height
        if (turn != 0) {
            if (turn % 180 != 0) {
                wide = height
                tall = width
            }
            c.translate(width / 2f, height / 2f)
            c.rotate(turn.toFloat())
            c.translate(-wide / 2f, -tall / 2f)
        }
        when (step) {
            Step.READY -> drawSteps(c)
            Step.TURN -> drawTurn(c)
            Step.NONE -> Unit
        }
    }

    private fun panel(c: Canvas, w: Float, h: Float): Float {
        val x = (wide - w) / 2
        val y = tall - (if (turn == 0) raised.toFloat() else 8 * d) - h
        box.set(x, y, x + w, y + h)
        fill.color = 0xC8101317.toInt()
        c.drawRoundRect(box, 22 * d, 22 * d, fill)
        return y
    }

    private fun drawSteps(c: Canvas) {
        val w = minOf(wide - 16 * d, 372 * d)
        val h = 152 * d
        val top = panel(c, w, h)
        val left = box.left
        // The moving picture: somebody seen from above who turns on the spot with the phone held out.
        val cx = left + 62 * d
        val cy = top + 62 * d
        val r = 40 * d
        val t = SystemClock.uptimeMillis() % 5000 / 5000f
        val part = if (flat) 0.4f else 1f
        val begin = if (flat) -90f - 72f else -90f
        val now = begin + 360 * part * t
        line.strokeWidth = 5 * d
        line.color = 0x33FFFFFF
        box.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(box, begin, 360 * part, false, line)
        line.color = AMBER
        c.drawArc(box, begin, 360 * part * t, false, line)
        fill.color = PAPER
        c.drawCircle(cx, cy, 8 * d, fill)
        line.color = PAPER
        line.strokeWidth = 4 * d
        val a = now * PI / 180
        val px = cx + cos(a).toFloat() * 24 * d
        val py = cy + sin(a).toFloat() * 24 * d
        // Arms, then the phone across them.
        for (side in intArrayOf(-1, 1)) {
            val s = a + side * 0.9
            c.drawLine(cx + cos(s).toFloat() * 9 * d, cy + sin(s).toFloat() * 9 * d, px, py, line)
        }
        c.save()
        c.rotate(now, px, py)
        box.set(px - 2.5f * d, py - 8 * d, px + 2.5f * d, py + 8 * d)
        fill.color = AMBER
        c.drawRoundRect(box, 2 * d, 2 * d, fill)
        c.restore()

        text.typeface = plain
        text.textSize = minOf(13 * sp, 15 * d)
        text.textAlign = Paint.Align.LEFT
        val steps = if (flat) listOf("1  Hold the phone upright or across", "2  Press the button once", "3  Turn around, or go up or down", "4  Press again to finish")
        else listOf("1  Hold upright, look straight ahead", "2  Press, then walk around the phone", "3  Point it straight up at the sky", "4  Point it straight down")
        steps.forEachIndexed { i, s -> fit(c, s, left + 120 * d, top + (28 + 23 * i) * d, left + w - 12 * d - (left + 120 * d), PAPER) }
        status(c, (left + left + w) / 2, top + h - 17 * d)
        postInvalidateOnAnimation()
    }

    private fun drawTurn(c: Canvas) {
        val p = go ?: return
        if (p.stage > 0) return drawCap(c, p)
        val w = 250 * d
        val h = 176 * d
        val top = panel(c, w, h)
        val cx = wide / 2f
        val cy = top + 70 * d
        val r = 46 * d
        box.set(cx - r, cy - r, cx + r, cy + r)
        val n = p.slices.size
        val sweep = 360f / n
        // The ring turns with the person, so that "ahead" is always at the top.
        val here = (p.az * 180 / PI).toFloat()
        line.strokeWidth = 9 * d
        line.strokeCap = Paint.Cap.BUTT
        for (i in 0 until n) {
            line.color = if (p.slices[i]) AMBER else 0x40FFFFFF
            c.drawArc(box, -90 + i * sweep - here + 0.6f, sweep - 1.2f, false, line)
        }
        line.strokeCap = Paint.Cap.ROUND
        // You are here.
        fill.color = PAPER
        val path = Path().apply {
            moveTo(cx, cy - r - 8 * d)
            lineTo(cx - 7 * d, cy - r - 19 * d)
            lineTo(cx + 7 * d, cy - r - 19 * d)
            close()
        }
        c.drawPath(path, fill)
        text.textAlign = Paint.Align.CENTER
        text.typeface = bold
        text.color = PAPER
        text.textSize = 19 * d
        c.drawText("${p.slices.count { it } * 360 / n}°", cx, cy + 7 * d, text)
        // Arrows on the side to turn to, running in that direction.
        val phase = SystemClock.uptimeMillis() % 900 / 900f
        for (k in 0..2) {
            val from = r + (20 + 14 * k) * d
            val x = cx + way * from
            line.color = AMBER
            line.alpha = (80 + 175 * (1 - abs(((phase * 3 - k) + 3) % 3 - 0.5f).coerceAtMost(1f))).toInt().coerceIn(60, 255)
            line.strokeWidth = 4 * d
            if (upDown) {
                // Beside the ring, pointing the way the phone goes.
                val ax = cx + r + 34 * d
                val ay = cy + way * (14 * k - 14) * d
                c.drawLine(ax - 9 * d, ay, ax, ay + way * 8 * d, line)
                c.drawLine(ax, ay + way * 8 * d, ax + 9 * d, ay, line)
                continue
            }
            c.drawLine(x, cy - 9 * d, x + way * 8 * d, cy, line)
            c.drawLine(x + way * 8 * d, cy, x, cy + 9 * d, line)
        }
        line.alpha = 255
        status(c, cx, top + h - 20 * d)
        postInvalidateOnAnimation()
    }

    /** A phone seen from the side that has to be brought onto the arrow. */
    private fun drawCap(c: Canvas, p: WorldShot.Progress) {
        val w = 250 * d
        val h = 176 * d
        val top = panel(c, w, h)
        val cx = wide / 2f
        val cy = top + 70 * d
        val r = 46 * d
        val up = p.stage == 1
        line.strokeWidth = 5 * d
        line.color = 0x40FFFFFF
        box.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(box, -90f, 180f, false, line)
        // Where to go: a mark at the top or at the bottom, beating gently.
        val beat = 1 + 0.15f * sin(SystemClock.uptimeMillis() % 800 / 800f * 2 * PI).toFloat()
        fill.color = AMBER
        c.drawCircle(cx, if (up) cy - r else cy + r, 8 * d * beat, fill)
        // Where the camera looks now.
        val a = -p.elevation * PI / 180
        line.color = if (good) 0xFF8FE388.toInt() else PAPER
        c.drawLine(cx, cy, cx + cos(a).toFloat() * r * 0.8f, cy + sin(a).toFloat() * r * 0.8f, line)
        fill.color = line.color
        c.drawCircle(cx + cos(a).toFloat() * r, cy + sin(a).toFloat() * r, 6 * d, fill)
        text.typeface = plain
        text.textSize = 12 * d
        text.textAlign = Paint.Align.CENTER
        text.color = MUTED
        c.drawText("press to skip", cx, top + h - 6 * d, text)
        status(c, cx, top + h - 26 * d)
        postInvalidateOnAnimation()
    }

    private fun status(c: Canvas, cx: Float, y: Float) {
        text.typeface = bold
        text.textSize = minOf(16 * sp, 18 * d)
        text.textAlign = Paint.Align.CENTER
        text.color = if (good) 0xFF8FE388.toInt() else AMBER
        val mark = if (up > 0) "↑  " else if (up < 0) "↓  " else ""
        c.drawText(mark + say, cx, y, text)
    }

    private fun fit(c: Canvas, s: String, x: Float, y: Float, room: Float, color: Int) {
        text.color = color
        val was = text.textSize
        val wide = text.measureText(s)
        if (wide > room) text.textSize = was * room / wide
        c.drawText(s, x, y, text)
        text.textSize = was
    }
}
