package io.github.sensengutierrez.lumacam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** The zoom wheel: a large disc rising from the bottom of the viewfinder that turns under a fixed marker. */
class ZoomDial(context: Context) : View(context) {
    var stops = listOf(1f)
        set(v) {
            field = v
            invalidate()
        }
    var zoom = 1f
        set(v) {
            field = v
            invalidate()
        }

    /** Focal length of the main lens in 35 mm terms, or 0 when unknown. */
    var mainFocal = 0f

    private val d = context.resources.displayMetrics.density
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB8101216.toInt() }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val bold = Typeface.create("sans-serif-medium", Typeface.BOLD)
    private val marker = Path()

    private fun angle(z: Float) = ln(z / zoom) / LN2 * OCTAVE

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val r = width * 0.78f
        val cy = r + 2 * d
        canvas.drawCircle(cx, cy, r, disc)
        line.style = Paint.Style.STROKE
        line.strokeWidth = d
        line.color = 0x40FFFFFF
        canvas.drawCircle(cx, cy, r, line)

        val lo = stops.first()
        val hi = stops.last()
        // Small ticks, evenly spaced on the wheel.
        var i = 0
        while (true) {
            val z = lo * 2f.pow(i / 8f)
            if (z > hi * 1.001f) break
            if (stops.none { abs(ln(z / it)) < 0.05f }) tick(canvas, cx, cy, r, angle(z), 9 * d, d, 0x80FFFFFF.toInt())
            i++
        }
        for (s in stops) {
            val a = angle(s)
            if (abs(a) > 62f) continue
            tick(canvas, cx, cy, r, a, 16 * d, 2 * d, PAPER)
            // The stop under the marker gives way to the live value.
            if (abs(a) > 9f) caption(canvas, cx, cy, r, a, zoomText(s), s, PAPER, MUTED)
        }
        caption(canvas, cx, cy, r, 0f, zoomText(zoom) + "×", zoom, AMBER, AMBER)
        marker.rewind()
        marker.moveTo(cx - 6 * d, cy - r - 1 * d)
        marker.lineTo(cx + 6 * d, cy - r - 1 * d)
        marker.lineTo(cx, cy - r + 13 * d)
        marker.close()
        line.style = Paint.Style.FILL
        line.color = AMBER
        canvas.drawPath(marker, line)
    }

    private fun tick(c: Canvas, cx: Float, cy: Float, r: Float, deg: Float, length: Float, width: Float, color: Int) {
        if (abs(deg) > 62f) return
        val a = deg * PI.toFloat() / 180
        line.style = Paint.Style.STROKE
        line.strokeWidth = width
        line.color = color
        val top = r - 6 * d
        c.drawLine(cx + sin(a) * top, cy - cos(a) * top, cx + sin(a) * (top - length), cy - cos(a) * (top - length), line)
    }

    private fun caption(
        c: Canvas, cx: Float, cy: Float, r: Float, deg: Float, big: String, z: Float, color: Int, small: Int,
    ) {
        c.save()
        c.rotate(deg, cx, cy)
        text.typeface = bold
        text.textSize = 19 * d
        text.color = color
        c.drawText(big, cx, cy - r + 44 * d, text)
        if (mainFocal > 0f) {
            text.typeface = Typeface.DEFAULT
            text.textSize = 11 * d
            text.color = small
            c.drawText("${(mainFocal * z).roundToInt()} mm", cx, cy - r + 60 * d, text)
        }
        c.restore()
    }

    companion object {
        const val LN2 = 0.6931472f

        /** Degrees of wheel per doubling of the zoom. */
        const val OCTAVE = 36f
    }
}

/**
 * Holds the zoom buttons and the dial in the same place. A tap reaches the buttons; a sideways drag or a long press
 * brings up the dial and turns it.
 */
class ZoomControl(context: Context, private val buttons: View, val dial: ZoomDial) : FrameLayout(context) {
    var onZoom: (Float) -> Unit = {}
    var zoomNow: () -> Float = { 1f }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var turning = false
    private val hide = Runnable { show(false) }
    private val press = Runnable {
        turning = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        show(true)
    }

    init {
        dial.visibility = GONE
    }

    val open get() = dial.visibility == VISIBLE

    /** Shows the dial for a moment, for example during a pinch. */
    fun peek() {
        show(true)
        hideSoon()
    }

    fun close() {
        removeCallbacks(hide)
        show(false)
    }

    private fun hideSoon() {
        removeCallbacks(hide)
        postDelayed(hide, 1400)
    }

    private fun show(on: Boolean) {
        removeCallbacks(hide)
        if (on == open) return
        dial.visibility = if (on) VISIBLE else GONE
        buttons.visibility = if (on) INVISIBLE else VISIBLE
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                lastX = e.x
                turning = false
                if (open) removeCallbacks(hide) else postDelayed(press, 350)
            }
            MotionEvent.ACTION_MOVE -> if (turning || abs(e.x - downX) > slop) {
                removeCallbacks(press)
                turning = true
                lastX = e.x
                show(true)
                return true
            } else if (abs(e.y - downY) > slop) removeCallbacks(press)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(press)
                if (open) hideSoon()
                return turning
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            // Only the buttons and the open dial take touches; elsewhere the viewfinder below gets them.
            MotionEvent.ACTION_DOWN -> return open || e.y > height - buttons.height
            MotionEvent.ACTION_MOVE -> {
                if (!turning && abs(e.x - downX) <= slop) return true
                if (!turning) {
                    turning = true
                    removeCallbacks(press)
                    lastX = e.x
                    show(true)
                }
                // The wheel follows the finger: one octave is OCTAVE degrees of its rim.
                val rim = width * 0.78f * PI.toFloat() / 180 * ZoomDial.OCTAVE
                val before = zoomNow()
                onZoom(before * 2f.pow(-(e.x - lastX) / rim))
                lastX = e.x
                val after = zoomNow()
                if (dial.stops.any { (before < it) != (after < it) }) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(press)
                turning = false
                if (open) hideSoon()
            }
        }
        return true
    }
}
