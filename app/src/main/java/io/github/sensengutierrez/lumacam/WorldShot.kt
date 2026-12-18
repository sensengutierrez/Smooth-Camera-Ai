package io.github.sensengutierrez.lumacam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * One turn on the spot: picks frames from the live picture by the direction the phone points in and hands them to a
 * [Sweep]. Callbacks arrive on the main thread.
 */
class WorldShot(
    context: Context, tanX: Float, tanY: Float, private val worker: Executor, private val pretend: Boolean,
    /** An ordinary panorama: any width, seen parts only, and sharper. */
    private val flat: Boolean,
    private val onTurn: (degrees: Int, tooFast: Boolean) -> Unit, private val onFull: () -> Unit,
) : SensorEventListener, FrameTap {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val main = Handler(Looper.getMainLooper())
    private val sweep = if (flat) Sweep(tanX, tanY, 5400, 45f) else Sweep(tanX, tanY)
    private val waiting = AtomicInteger()

    private val times = LongArray(64)
    private val turns = Array(64) { FloatArray(9) }
    private var head = 0

    private var lastAz = 0f
    private var lastTick = 0L
    private val slices = BooleanArray((360 / Sweep.STEP).toInt())
    private var shown = -1
    private var wasFast = false
    private var full = false
    @Volatile private var open = true

    /** Direction the turn began in, in radians. */
    var front = 0f
        private set
    val available get() = sensor != null || pretend

    fun start() {
        if (sensor != null && !pretend) sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    /** Stops taking frames. [done] gets the sphere, or null when too little was seen. */
    /** Whether stopping now would give a picture. */
    val enough get() = if (flat) sweep.covered() > 0.03f else sweep.covered() >= 0.3f

    fun stop(done: (ArrayPix?) -> Unit) {
        open = false
        sensors.unregisterListener(this)
        worker.execute {
            val result = try {
                if (flat) sweep.flat()?.let { if (tip != null) Sweep.stand(it) else it } else if (sweep.covered() < 0.3f) null else sweep.finish()
            } catch (e: Throwable) {
                Log.e("LumaCam", "world", e)
                null
            }
            Log.i("LumaCam", "world: ${sweep.frames} frames, covered ${sweep.covered()}")
            done(result)
        }
    }

    override fun onSensorChanged(e: SensorEvent) = synchronized(times) {
        head = (head + 1) % times.size
        times[head] = e.timestamp
        SensorManager.getRotationMatrixFromVector(turns[head], e.values)
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit

    /** The attitude when the frame was exposed. Camera clocks differ between phones, so the plausible one is used. */
    private fun attitude(frameTime: Long): FloatArray? {
        if (pretend && stage > 0) {
            // Looking straight up, then straight down.
            return if (stage == 1) floatArrayOf(1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, -1f) else floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        }
        if (pretend) {
            val t = SystemClock.elapsedRealtime() / 1000.0 * 14 * PI / 180
            val c = cos(t).toFloat()
            val s = sin(t).toFloat()
            return floatArrayOf(c, 0f, -s, -s, 0f, -c, 0f, 1f, 0f)
        }
        val now = SystemClock.elapsedRealtimeNanos()
        val age = listOf(now - frameTime, System.nanoTime() - frameTime).firstOrNull { it in 0..500_000_000L } ?: 60_000_000L
        val at = now - age
        synchronized(times) {
            val i = times.indices.filter { times[it] != 0L }.minByOrNull { abs(times[it] - at) } ?: return null
            return turns[i].clone()
        }
    }

    private var pending: FloatArray? = null
    @Volatile private var reopen: List<Int>? = null
    private var checks = 0

    // A panorama may go around or up and down; which one shows in the first few degrees.
    private var begun: FloatArray? = null
    private var firstFrame: ArrayPix? = null
    @Volatile private var tip: FloatArray? = null
    @Volatile private var decided = !flat

    /** True when the way of a panorama is known. Until then the first frame waits. */
    private fun decide(r: FloatArray): Boolean {
        if (decided) return true
        val first = begun ?: return false
        var across = Sweep.azimuth(r) - Sweep.azimuth(first)
        if (across > PI) across -= (2 * PI).toFloat()
        if (across < -PI) across += (2 * PI).toFloat()
        across *= cos(Sweep.elevation(first))
        val along = Sweep.elevation(r) - Sweep.elevation(first)
        if (maxOf(abs(across), abs(along)) < 5 * PI / 180) return false
        if (abs(along) > 1.2f * abs(across)) tip = Sweep.tipped(first)
        decided = true
        val from = seen(first)
        slices[Math.floorMod(kotlin.math.floor(Sweep.azimuth(from) * 180 / PI / Sweep.STEP).toInt(), slices.size)] = true
        worker.execute {
            firstFrame?.let { sweep.add(it, from) }
            firstFrame = null
        }
        return true
    }

    private fun seen(r: FloatArray) = tip?.let { Sweep.times(it, r) } ?: r

    /** How the turn is going: slices seen, direction now, whether it is too fast, and degrees above (+) the first view. */
    class Progress(val slices: BooleanArray, val az: Float, val fast: Boolean, val above: Float, val upDown: Boolean, val stage: Int, val elevation: Float)

    var onProgress: ((Progress) -> Unit)? = null
    private var told = 0L

    /** 0 the circle, 1 the sky, 2 the ground, 3 done. */
    @Volatile private var stage = 0
    private var stageSince = 0L
    private var calmSince = 0L

    private fun next() {
        stage++
        stageSince = SystemClock.elapsedRealtime()
        calmSince = 0L
        if (stage == 3) main.post { if (open) onFull() }
    }

    /** Waits until the phone looks at the sky or the ground and is still. */
    private fun wantsCap(r: FloatArray): Boolean {
        val e = Sweep.elevation(r)
        tell(Sweep.azimuth(r), e, false)
        if (stage > 2 || waiting.get() > 0) return false
        val now = SystemClock.elapsedRealtime()
        val there = if (stage == 1) e > 1.25f else e < -1.2f
        if (!there) calmSince = 0L else if (calmSince == 0L) calmSince = now
        if (!there || now - calmSince < 500) return false
        pending = r
        capping = true
        return true
    }

    private var capping = false
    private var firstElevation: Float? = null

    private fun tell(az: Float, elevation: Float, fast: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - told < 70) return
        told = now
        val first = firstElevation ?: elevation.also { firstElevation = it }
        val p = Progress(slices.clone(), az, fast, ((elevation - first) * 180 / PI).toFloat(), tip != null, stage, (elevation * 180 / PI).toFloat())
        main.post { if (open) onProgress?.invoke(p) }
    }

    override fun wants(time: Long): Boolean {
        if (!open) return false
        val raw = attitude(time) ?: return false
        if (stage > 0) return wantsCap(raw)
        if (begun == null) {
            begun = raw
            if (!decided) {
                pending = raw
                return true
            }
        }
        if (!decide(raw)) return false
        val r = seen(raw)
        // Slices that stayed open although the circle seemed closed.
        reopen?.let { list ->
            reopen = null
            for (s in list) slices[s] = false
            full = false
        }
        // Straight up or down there is no direction to speak of.
        val elevation = Sweep.elevation(r)
        // Where the picture will sit, not where the sensor says: the two drift apart, and the ring would close too early.
        var az = Sweep.azimuth(r) + sweep.fixAz
        if (az > PI) az -= (2 * PI).toFloat()
        if (az < -PI) az += (2 * PI).toFloat()
        if (abs(elevation) > 1.2f) {
            tell(az, elevation, false)
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (lastTick == 0L) {
            front = az
            lastAz = az
            lastTick = now
        }
        var d = az - lastAz
        if (d > PI) d -= (2 * PI).toFloat()
        if (d < -PI) d += (2 * PI).toFloat()
        val fast = abs(d) * 180 / PI / ((now - lastTick).coerceAtLeast(1) / 1000.0) > 55
        lastAz = az
        lastTick = now
        // The circle is done when every slice of it has a frame, however often the person has to come round for it.
        val slice = Math.floorMod(kotlin.math.floor(az * 180 / PI / Sweep.STEP).toInt(), slices.size)
        val take = !slices[slice] && waiting.get() <= 4
        if (take) slices[slice] = true
        val have = slices.count { it }
        tell(az, elevation, fast)
        if (have != shown || fast != wasFast) {
            shown = have
            wasFast = fast
            main.post { if (open) onTurn(have * 360 / slices.size, fast) }
        }
        if (have == slices.size && !full) {
            full = true
            worker.execute {
                val gaps = if (checks++ < 3) sweep.gaps() else emptyList()
                Log.i("LumaCam", "circle closed, ${gaps.size} gaps, ${Math.toDegrees(sweep.fixAz.toDouble()).toInt()} degrees off")
                if (gaps.isNotEmpty()) reopen = gaps else if (flat) main.post { if (open) onFull() } else next()
            }
        }
        if (!take) return false
        pending = r
        return true
    }

    override fun frame(px: ByteBuffer, w: Int, h: Int) {
        val r = pending ?: return
        val first = !decided
        val cap = capping
        capping = false
        waiting.incrementAndGet()
        if (cap) next()
        worker.execute {
            try {
                val pix = ArrayPix(w, h)
                px.asIntBuffer().get(pix.px)
                // Bytes are R, G, B, A.
                for (i in pix.px.indices) {
                    val p = pix.px[i]
                    pix.px[i] = (255 shl 24) or (p and 255 shl 16) or (p and 0xFF00) or (p ushr 16 and 255)
                }
                if (cap) sweep.cap(pix, r) else if (first) firstFrame = pix else sweep.add(pix, r)
            } catch (e: Throwable) {
                Log.e("LumaCam", "world frame", e)
            } finally {
                waiting.decrementAndGet()
            }
        }
    }
}

/** Someone who needs frames of the live picture, upright and without effects. Called on the GL thread. */
interface FrameTap {
    fun wants(time: Long): Boolean
    fun frame(px: ByteBuffer, w: Int, h: Int)
}
