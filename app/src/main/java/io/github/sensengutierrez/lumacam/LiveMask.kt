package io.github.sensengutierrez.lumacam

import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Executors

enum class Dof { OFF, SUBJECT, SPOT }

/** Finds the subject in frames of the live preview: people quickly, and anything else with the finder that photos use. */
class LiveMask {
    private val people = lazy {
        Segmentation.getClient(
            SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build(),
        )
    }
    private val things = lazy {
        SubjectSegmentation.getClient(SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build())
    }
    private val thread = Executors.newSingleThreadExecutor()

    /** Answers that arrive after the end are dropped. */
    private val worker = Executor {
        try {
            thread.execute(it)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.i("LumaCam", "late answer")
        }
    }

    /** Not asked again before this time, because Play services still has to fetch the finder. */
    @Volatile private var thingsFrom = 0L

    /** Where the person tapped, 0..1 from the top left; follows the subject. Null takes everything that stands out. */
    @Volatile var pick: FloatArray? = null

    /**
     * [px] is RGBA, top row first. [done] gets null when there is no subject. [anything]: look for things right away;
     * otherwise people come first, which is fast enough for video.
     */
    fun find(px: ByteBuffer, w: Int, h: Int, anything: Boolean, on: Executor, done: (Plane?) -> Unit) {
        if (Ai.pretend) {
            val p = Ai.oval(w, h)
            worker.execute { picked(p).let { q -> on.execute { done(q) } } }
            return
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(px)
        val ready = SystemClock.elapsedRealtime() >= thingsFrom
        fun answer(p: Plane?) {
            val kept = p?.let(::picked)
            on.execute { done(kept) }
        }
        if (anything && ready) thing(bmp) { p, broken -> if (broken) person(bmp, ::answer) else answer(p) }
        else person(bmp) { p -> if (p == null && ready) thing(bmp) { q, _ -> answer(q) } else answer(p) }
    }

    private fun picked(p: Plane): Plane {
        val at = pick ?: return p
        val part = Pick.part(p, at[0], at[1]) ?: return p
        // The point moves with the subject's middle.
        var x = 0f
        var y = 0f
        var n = 0f
        for (i in part.v.indices) if (part.v[i] > 0.5f) {
            x += i % part.w
            y += i / part.w
            n++
        }
        if (n > 0 && pick === at) pick = floatArrayOf((x / n + 0.5f) / part.w, (y / n + 0.5f) / part.h)
        return part
    }

    private fun person(bmp: Bitmap, done: (Plane?) -> Unit) {
        try {
            people.value.process(InputImage.fromBitmap(bmp, 0)).addOnCompleteListener(worker) { task ->
                val mask = if (task.isSuccessful) task.result else null
                done(mask?.let {
                    val plane = Plane(it.width, it.height)
                    it.buffer.rewind()
                    it.buffer.asFloatBuffer().get(plane.v)
                    if (Masks.clean(plane) == null) null else plane
                })
            }
        } catch (e: RuntimeException) {
            done(null)
        }
    }

    private fun thing(bmp: Bitmap, done: (Plane?, Boolean) -> Unit) {
        try {
            things.value.process(InputImage.fromBitmap(bmp, 0)).addOnCompleteListener(worker) { task ->
                val buf = if (task.isSuccessful) task.result.foregroundConfidenceMask else null
                if (buf == null) {
                    thingsFrom = SystemClock.elapsedRealtime() + 8000
                    done(null, true)
                } else {
                    val plane = Plane(bmp.width, bmp.height)
                    buf.rewind()
                    if (buf.remaining() == plane.v.size) {
                        buf.get(plane.v)
                        done(Masks.clean(plane), false)
                    } else done(null, true)
                }
            }
        } catch (e: RuntimeException) {
            done(null, true)
        }
    }

    fun close() {
        if (people.isInitialized()) people.value.close()
        if (things.isInitialized()) things.value.close()
        thread.shutdown()
    }
}
