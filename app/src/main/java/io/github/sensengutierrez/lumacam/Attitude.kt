package io.github.sensengutierrez.lumacam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock

/** Remembers the last second of the phone's movement, to look up how it was turned when a frame was exposed. */
class Attitude(context: Context) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val times = LongArray(256)
    private val turns = Array(256) { FloatArray(4) }
    private var head = -1
    private var count = 0
    private var on = false
    val available get() = sensor != null

    fun start() {
        if (on || sensor == null) return
        on = true
        sensors.registerListener(this, sensor, 5000)
    }

    fun stop() {
        if (on) sensors.unregisterListener(this)
        on = false
        synchronized(times) { count = 0 }
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(e: SensorEvent) {
        val q = FloatArray(4)
        SensorManager.getQuaternionFromVector(q, e.values) // w first
        synchronized(times) {
            head = (head + 1) % times.size
            times[head] = e.timestamp
            turns[head] = floatArrayOf(q[1], q[2], q[3], q[0])
            if (count < times.size) count++
        }
    }

    /** [frame] is the camera's time stamp; phones count it from one of two clocks, so the plausible one is taken. */
    fun at(frame: Long): FloatArray? {
        val now = SystemClock.elapsedRealtimeNanos()
        val age = listOf(now - frame, System.nanoTime() - frame).firstOrNull { it in 0..600_000_000L } ?: return null
        // Middle of the exposure and of the sensor's line-by-line reading.
        val t = now - age + 12_000_000L
        synchronized(times) {
            if (count < 2) return null
            var i = head
            repeat(count - 1) {
                val before = (i - 1 + times.size) % times.size
                if (times[before] <= t) {
                    val span = (times[i] - times[before]).coerceAtLeast(1)
                    val k = ((t - times[before]).toFloat() / span).coerceIn(0f, 1f)
                    return Quat.slerp(turns[before], turns[i], k)
                }
                i = before
            }
        }
        return null
    }
}
