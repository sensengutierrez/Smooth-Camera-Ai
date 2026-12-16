package io.github.sensengutierrez.lumacam

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteBuffer
import java.util.concurrent.Executor

enum class Dof { OFF, SUBJECT, SPOT }

/** The person finder in its fast mode, for frames of the live preview. */
class LiveMask {
    private val client = lazy {
        Segmentation.getClient(
            SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build(),
        )
    }

    /** [px] is RGBA, top row first. [done] gets null when nobody is in view. */
    fun find(px: ByteBuffer, w: Int, h: Int, on: Executor, done: (Plane?) -> Unit) {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(px)
        try {
            client.value.process(InputImage.fromBitmap(bmp, 0)).addOnCompleteListener(on) { task ->
                val mask = if (task.isSuccessful) task.result else null
                done(mask?.let {
                    val plane = Plane(it.width, it.height)
                    it.buffer.rewind()
                    it.buffer.asFloatBuffer().get(plane.v)
                    if (Masks.clean(plane) == null) null else plane
                })
            }
        } catch (e: RuntimeException) {
            on.execute { done(null) }
        }
    }

    fun close() {
        if (client.isInitialized()) client.value.close()
    }
}
