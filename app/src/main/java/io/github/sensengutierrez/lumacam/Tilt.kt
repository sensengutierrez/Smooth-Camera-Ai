package io.github.sensengutierrez.lumacam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/** Where "up" is on the screen, by gravity. [onChange] runs on the main thread. */
class Tilt(context: Context, private val onChange: (Tilt) -> Unit) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? =
        sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val g = FloatArray(3)
    private var fresh = true

    /** Degrees that "up" leans clockwise on the screen, or null when the phone looks too far up or down to tell. */
    var up: Float? = null
        private set

    /** Degrees that the back camera looks below the horizon. */
    var down = 0f
        private set

    /** The lean against the nearest way of holding the phone. */
    val lean: Float? get() = up?.let { it - 90 * Math.round(it / 90) }

    fun start() {
        fresh = true
        if (sensor != null) sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    fun stop() {
        sensors.unregisterListener(this)
        up = null
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(e: SensorEvent) {
        val k = if (fresh) 1f else 0.3f
        fresh = false
        for (i in 0..2) g[i] += (e.values[i] - g[i]) * k
        val all = sqrt(g[0] * g[0] + g[1] * g[1] + g[2] * g[2])
        up = if (all < 1f || abs(g[2]) > 0.6f * all) null else Math.toDegrees(atan2(g[0], g[1]).toDouble()).toFloat()
        if (all >= 1f) down = Math.toDegrees(kotlin.math.asin((g[2] / all).coerceIn(-1f, 1f)).toDouble()).toFloat()
        onChange(this)
    }
}
