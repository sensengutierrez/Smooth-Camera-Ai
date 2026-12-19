package io.github.sensengutierrez.lumacam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

const val INK = 0xFF000000.toInt()
const val PAPER = 0xFFF4EDE2.toInt()
const val MUTED = 0xFFA9A49B.toInt()
const val AMBER = 0xFFFFB454.toInt()
const val RED = 0xFFFF5A4F.toInt()
private const val GLASS = 0xB31C2128.toInt()
private const val RIM = 0x33FFFFFF

fun Context.dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

fun Context.glass(radius: Int, fill: Int = GLASS) = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(radius).toFloat()
    setStroke(maxOf(1, dp(1) / 2), RIM)
}

fun Context.label(text: String, size: Float = 14f, color: Int = PAPER) = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(color)
}

/** A rounded, tappable text button with a full-size touch target. */
fun Context.pill(text: String, onClick: () -> Unit) = label(text, 13f).apply {
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    gravity = Gravity.CENTER
    minWidth = dp(48)
    minHeight = dp(44)
    setPadding(dp(14), 0, dp(14), 0)
    background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), glass(22), null)
    setOnClickListener { onClick() }
}

fun TextView.highlight(on: Boolean) {
    setTextColor(if (on) AMBER else PAPER)
    isSelected = on
}

fun Context.row() = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
}

fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

fun lp(w: Int, h: Int, weight: Float = 0f, margin: Int = 0) =
    LinearLayout.LayoutParams(w, h, weight).apply { setMargins(margin, margin, margin, margin) }

const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

/** A round or square icon button with a 44dp touch target. */
fun Context.icon(res: Int, name: String, onClick: () -> Unit) = ImageView(this).apply {
    setImageResource(res)
    contentDescription = name
    val p = dp(10)
    setPadding(p, p, p, p)
    imageTintList = ColorStateList.valueOf(PAPER)
    background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, GradientDrawable().apply {
        cornerRadius = dp(22).toFloat()
        setColor(-1)
    })
    setOnClickListener { onClick() }
}

fun ImageView.highlight(on: Boolean) {
    imageTintList = ColorStateList.valueOf(if (on) AMBER else PAPER)
    isSelected = on
}

/** A menu entry: a round glass button with its name and current value underneath. */
class Tile(context: Context, res: Int, name: String, onClick: () -> Unit, small: Boolean = false) : LinearLayout(context) {
    private val image = ImageView(context).apply {
        setImageResource(res)
        val p = context.dp(if (small) 12 else 15)
        setPadding(p, p, p, p)
    }
    private val title = context.label(name, if (small) 11f else 12f)
    private val value = context.label("", if (small) 10f else 11f, MUTED)

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setPadding(0, context.dp(if (small) 3 else 5), 0, context.dp(if (small) 3 else 5))
        val size = context.dp(if (small) 46 else 56)
        addView(image, LayoutParams(size, size))
        addView(title, LayoutParams(WRAP, WRAP).apply { topMargin = context.dp(if (small) 3 else 5) })
        addView(value, LayoutParams(WRAP, WRAP))
        title.maxLines = 1
        value.maxLines = 1
        contentDescription = name
        isFocusable = true
        setOnClickListener { onClick() }
        show(false, "")
    }

    fun show(on: Boolean, state: String, enabled: Boolean = true) {
        isSelected = on
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.35f
        val tint = if (on) AMBER else PAPER
        image.imageTintList = ColorStateList.valueOf(tint)
        title.setTextColor(tint)
        value.text = state
        image.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            if (on) intArrayOf(0x40FFB454, 0x1AFFB454) else intArrayOf(0x33FFFFFF, 0x12FFFFFF),
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(maxOf(1, context.dp(1)), if (on) 0xB3FFB454.toInt() else 0x40FFFFFF)
        }
    }
}

/** "Label ---o--- value" control. [onChange] runs only for changes made by the person. */
fun Context.sliderRow(
    name: String, max: Int, start: Int, format: (Int) -> String, onChange: (Int) -> Unit,
): LinearLayout = row().apply {
    minimumHeight = dp(44)
    val value = label(format(start), 13f, AMBER).apply { gravity = Gravity.END }
    addView(label(name, 13f, MUTED), lp(dp(72), WRAP))
    addView(SeekBar(context).apply {
        this.max = max
        progress = start
        contentDescription = name
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, p: Int, user: Boolean) {
                value.text = format(p)
                if (user) onChange(p)
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
    }, lp(0, dp(44), 1f))
    addView(value, lp(dp(76), WRAP))
}

/** Rule-of-thirds lines plus the tap-to-focus ring. */
class OverlayView(context: Context) : View(context) {
    var grid = false
        set(v) {
            field = v
            invalidate()
        }
    /** Where "up" is on the screen in degrees, or null to show no level line. */
    var up: Float? = null
        set(v) {
            if (v == field || (v != null && field != null && kotlin.math.abs(v - field!!) < 0.2f)) return
            field = v
            invalidate()
        }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = context.dp(2).toFloat()
        strokeCap = Paint.Cap.ROUND
        setShadowLayer(context.dp(1).toFloat(), 0f, 0f, 0x80000000.toInt())
    }

    /** Two fixed ticks and a line that follows the horizon; it turns amber when the phone is straight. */
    private fun drawLevel(canvas: Canvas, up: Float) {
        val rest = 90f * Math.round(up / 90)
        val cx = width / 2f
        val cy = height / 2f
        val r = context.dp(34).toFloat()
        val straight = kotlin.math.abs(up - rest) < 0.8f
        bar.color = if (straight) AMBER else 0xCCFFFFFF.toInt()
        canvas.save()
        canvas.rotate(rest, cx, cy)
        canvas.drawLine(cx - r * 1.5f, cy, cx - r * 1.2f, cy, bar)
        canvas.drawLine(cx + r * 1.2f, cy, cx + r * 1.5f, cy, bar)
        canvas.rotate(if (straight) 0f else up - rest, cx, cy)
        canvas.drawLine(cx - r, cy, cx + r, cy, bar)
        canvas.restore()
    }
    private var fx = -1f
    private var fy = -1f
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF
        strokeWidth = context.dp(1).toFloat()
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AMBER
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2).toFloat()
    }
    private val hide = Runnable { fx = -1f; invalidate() }

    fun showFocus(x: Float, y: Float) {
        fx = x
        fy = y
        invalidate()
        removeCallbacks(hide)
        postDelayed(hide, 1500)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (grid) for (i in 1..2) {
            canvas.drawLine(w * i / 3, 0f, w * i / 3, h, line)
            canvas.drawLine(0f, h * i / 3, w, h * i / 3, line)
        }
        up?.let { drawLevel(canvas, it) }
        if (fx >= 0) canvas.drawCircle(fx, fy, context.dp(32).toFloat(), ring)
    }
}

/** The shutter: white for photos, red for video, a red square while recording. */
class ShutterButton(context: Context) : View(context) {
    var video = false
        set(v) {
            field = v
            invalidate()
        }
    var recording = false
        set(v) {
            field = v
            invalidate()
        }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        isClickable = true
        isFocusable = true
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        val d = context.dp(1).toFloat()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4 * d
        paint.color = PAPER
        canvas.drawCircle(c, c, c - 3 * d, paint)
        paint.style = Paint.Style.FILL
        paint.color = if (video) RED else PAPER
        paint.alpha = if (isEnabled) 255 else 110
        val inner = (c - 9 * d) * if (isPressed) 0.9f else 1f
        if (recording) {
            val s = inner * 0.5f
            canvas.drawRoundRect(c - s, c - s, c + s, c + s, 6 * d, 6 * d, paint)
        } else {
            canvas.drawCircle(c, c, inner, paint)
        }
    }
}
