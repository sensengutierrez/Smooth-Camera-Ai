package io.github.sensengutierrez.lumacam

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Turns one continuous zoom value into: which lens, how much digital zoom on it, and how much wide stretch.
 * [wide] is the ultrawide lens relative to the main one (about 0.6) when it is a camera of its own;
 * [mainMin] is below 1 when the main camera reaches the ultrawide by itself.
 */
class ZoomPlan(private val wide: Float?, private val mainMin: Float, mainMax: Float, private val canStretch: Boolean) {
    class Step(val useWide: Boolean, val cameraRatio: Float, val stretch: Float, val zoom: Float)

    /** The widest view the glass really gives. */
    val optical = if (mainMin < 0.95f) mainMin else wide ?: mainMin
    val min = if (canStretch && optical in 0.5f..0.85f) WIDEST else optical
    val max = minOf(MAX, mainMax).coerceAtLeast(min)

    /** [lockedTo] is the lens in use while recording, when lenses cannot be changed. */
    fun at(zoom: Float, lockedTo: Boolean? = null): Step {
        var z = zoom.coerceIn(min, max)
        val separate = wide != null && mainMin >= 0.95f
        val useWide = lockedTo ?: (separate && z < 0.995f)
        if (!useWide && separate && z < mainMin) z = mainMin
        val base = if (useWide) wide ?: 1f else 1f
        val stretch = if (z < optical) optical / z else 1f
        return Step(useWide, maxOf(z, optical) / base, stretch, z)
    }

    /** The stops printed on the dial and offered as buttons. */
    val stops: List<Float>
        get() = (listOf(min, optical) + listOf(1f, 2f, 3f, 5f)).filter { it in min..max }
            .distinctBy { (it * 10).roundToInt() }.sorted()

    companion object {
        const val WIDEST = 0.5f
        const val MAX = 5f
    }
}

fun zoomText(z: Float): String =
    if (abs(z - z.roundToInt()) < 0.05f) z.roundToInt().toString() else String.format(Locale.US, "%.1f", z)
