package io.github.sensengutierrez.lumacam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.File

/**
 * Writes a time-lapse. It has an encoder of its own because the camera's recorder shares its pictures with the
 * viewfinder: leaving some out for the one would make the other stutter. [turn]: clockwise degrees to show it upright.
 * [done] runs once on a background thread and tells whether [file] is a good video.
 */
class LapseRecorder(private val file: File, srcW: Int, srcH: Int, turn: Int, private val done: (Boolean) -> Unit) {
    val w: Int
    val h: Int
    val surface: Surface
    private val thread = HandlerThread("lapse").apply { start() }
    private val handler = Handler(thread.looper)
    private val codec: MediaCodec
    private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var track = -1
    private var first = -1L
    private var frames = 0
    private var ended = false

    init {
        muxer.setOrientationHint(turn)
        var made: Triple<MediaCodec, Surface, Pair<Int, Int>>? = null
        // Some encoders refuse unusual or large shapes; a smaller video is better than none.
        for (short in listOf(minOf(srcW, srcH), 1080, 720).filter { it <= minOf(srcW, srcH) }.distinct()) {
            val k = short.toFloat() / minOf(srcW, srcH)
            val size = if (k == 1f) srcW / 2 * 2 to srcH / 2 * 2 else Math.round(srcW * k / 16) * 16 to Math.round(srcH * k / 16) * 16
            made = open(size.first, size.second)?.let { Triple(it.first, it.second, size) } ?: continue
            break
        }
        if (made == null) {
            muxer.release()
            file.delete()
            thread.quit()
            throw IllegalStateException("no encoder for $srcW x $srcH")
        }
        codec = made.first
        surface = made.second
        w = made.third.first
        h = made.third.second
        Log.i("LumaCam", "time-lapse video $w x $h from $srcW x $srcH, turned $turn")
    }

    private fun open(w: Int, h: Int): Pair<MediaCodec, Surface>? {
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        return try {
            c.setCallback(Output(), handler)
            c.configure(
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    // Pictures that lie far apart have little in common, so they need more room than ordinary video.
                    setInteger(MediaFormat.KEY_BIT_RATE, (w.toLong() * h * 14).coerceIn(8_000_000, 70_000_000).toInt())
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            val s = c.createInputSurface()
            c.start()
            c to s
        } catch (e: Exception) {
            Log.w("LumaCam", "time-lapse encoder $w x $h", e)
            c.release()
            null
        }
    }

    private inner class Output : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, i: Int) = Unit

        override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
            if (ended || track >= 0) return
            track = muxer.addTrack(f)
            muxer.start()
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            Log.w("LumaCam", "time-lapse", e)
            end()
        }

        override fun onOutputBufferAvailable(c: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
            if (ended) return
            try {
                val buf = c.getOutputBuffer(i)
                if (buf != null && track >= 0 && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    if (first < 0) first = info.presentationTimeUs
                    info.presentationTimeUs -= first
                    muxer.writeSampleData(track, buf, info)
                    frames++
                }
                c.releaseOutputBuffer(i, false)
            } catch (e: IllegalStateException) {
                Log.w("LumaCam", "time-lapse buffer", e)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) end()
        }
    }

    private fun end() {
        if (ended) return
        ended = true
        val good = try {
            codec.stop()
            if (frames > 0) muxer.stop()
            frames > 0
        } catch (e: IllegalStateException) {
            Log.w("LumaCam", "time-lapse end", e)
            false
        }
        codec.release()
        muxer.release()
        surface.release()
        Log.i("LumaCam", "time-lapse: $frames pictures, good $good")
        done(good)
        thread.quitSafely()
    }

    /** Call after the last picture was drawn. */
    fun finish() = handler.post {
        if (ended) return@post
        try {
            codec.signalEndOfInputStream()
        } catch (e: IllegalStateException) {
            end()
        }
        handler.postDelayed(::end, 4000)
    }
}
