package io.github.sensengutierrez.lumacam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/** Keeps each world whole, privately, and turns it into a film on request ([WorldMovie]). */
object WorldVideo {
    private const val W = 720
    private const val H = 896

    private fun folder(context: Context) = File(context.filesDir, "worlds").apply { mkdirs() }

    /** Keeps [sphere], seen from [front], for a film later. Only the newest few are kept. */
    fun keep(context: Context, stamp: String, sphere: ArrayPix, front: Float) {
        val b = Bitmap.createBitmap(sphere.w, sphere.h, Bitmap.Config.ARGB_8888)
        b.setPixels(sphere.px, 0, sphere.w, 0, 0, sphere.w, sphere.h)
        File(folder(context), "${stamp}_f${front}.jpg").outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        b.recycle()
        folder(context).listFiles()?.sortedByDescending { it.lastModified() }?.drop(12)?.forEach { it.delete() }
    }

    /** The stamp in a world picture's name, e.g. IMG_20261219_104300_123_planet_me.jpg. */
    fun stampOf(name: String): String? {
        val m = Regex("^IMG_(.+?)_(planet|tunnel)").find(name) ?: return null
        return m.groupValues[1]
    }

    fun has(context: Context, name: String) = find(context, name) != null

    private fun find(context: Context, name: String): File? {
        val stamp = stampOf(name) ?: return null
        return folder(context).listFiles()?.firstOrNull { it.name.startsWith("${stamp}_f") }
    }

    /** Makes the film of the world behind the picture [name] into [out]. [progress] gets 0..100. */
    fun make(context: Context, name: String, out: File, progress: (Int) -> Unit): Boolean {
        val file = find(context, name) ?: return false
        val front = file.name.substringAfter("_f").removeSuffix(".jpg").toFloatOrNull() ?: 0f
        val b = BitmapFactory.decodeFile(file.path) ?: return false
        val pano = ArrayPix(b.width, b.height)
        b.getPixels(pano.px, 0, b.width, 0, 0, b.width, b.height)
        b.recycle()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 12_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, WorldMovie.FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var written = 0
        val info = MediaCodec.BufferInfo()
        fun drain(end: Boolean) {
            while (true) {
                val i = codec.dequeueOutputBuffer(info, if (end) 20_000L else 2_000L)
                if (i == MediaCodec.INFO_TRY_AGAIN_LATER) { if (!end) return else continue }
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    continue
                }
                if (i < 0) continue
                val buf = codec.getOutputBuffer(i)
                if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && track >= 0) {
                    // Frames are drawn as fast as they can be; the film gets an even beat of its own.
                    info.presentationTimeUs = written * 1_000_000L / WorldMovie.FPS
                    written++
                    muxer.writeSampleData(track, buf, info)
                }
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(i, false)
                if (eos) return
            }
        }
        val frame = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val pix = BitmapPix(frame)
        try {
            val n = WorldMovie.frames
            for (k in 0 until n) {
                WorldMovie.draw(pano, WorldMovie.shot(k / WorldMovie.FPS.toFloat(), front), pix)
                val c = surface.lockHardwareCanvas()
                c.drawBitmap(frame, 0f, 0f, null)
                surface.unlockCanvasAndPost(c)
                drain(false)
                progress(k * 100 / n)
            }
            codec.signalEndOfInputStream()
            drain(true)
        } finally {
            frame.recycle()
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            surface.release()
            try { if (track >= 0) muxer.stop() } catch (_: Exception) {}
            muxer.release()
        }
        return written > 0
    }
}
