package io.github.sensengutierrez.lumacam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture

/** The finished clip of a live photo; [at] is the moment of the photo within it, in microseconds. */
class LiveCut(val file: File, val at: Long)

/**
 * Keeps the last seconds of the viewfinder as compressed video, so that a photo can include the moments before it.
 * Frames are drawn into [surface] by the GL thread. There is no sound.
 */
class LiveClip(private val folder: File, srcW: Int, srcH: Int) {
    private class Sample(val data: ByteArray, val time: Long, val key: Boolean)

    private class Wish(val at: Long, val turn: Int, val until: Long, val answer: CompletableFuture<LiveCut?>)

    val w: Int
    val h: Int
    val shape = srcW to srcH
    private val thread = HandlerThread("live").apply { start() }
    private val handler = Handler(thread.looper)
    private val codec: MediaCodec
    val surface: Surface
    private var format: MediaFormat? = null
    private val samples = ArrayDeque<Sample>()
    private val wishes = ArrayList<Wish>()
    private var closed = false

    init {
        val k = minOf(1f, 720f / minOf(srcW, srcH))
        w = Math.round(srcW * k / 16) * 16
        h = Math.round(srcH * k / 16) * 16
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        surface = try {
            codec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(c: MediaCodec, i: Int) = Unit
                override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
                    format = f
                }
                override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                    Log.w("LumaCam", "live", e)
                }
                override fun onOutputBufferAvailable(c: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
                    if (closed) return
                    try {
                        val buf = c.getOutputBuffer(i)
                        if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            buf.position(info.offset).limit(info.offset + info.size)
                            val data = ByteArray(info.size).also { buf.get(it) }
                            samples += Sample(data, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                            trim()
                            askForKey(c)
                        }
                        c.releaseOutputBuffer(i, false)
                    } catch (e: IllegalStateException) {
                        Log.w("LumaCam", "live buffer", e)
                    }
                    val now = samples.lastOrNull()?.time ?: return
                    for (wish in wishes.filter { now >= it.until }) grant(wish)
                }
            }, handler)
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.createInputSurface().also { codec.start() }
        } catch (e: Exception) {
            codec.release()
            thread.quit()
            throw e
        }
    }

    private var asked = 0L

    /** A clip can only begin at a key frame, and some encoders make none after the first unless they are told to. */
    private fun askForKey(c: MediaCodec) {
        val now = samples.last().time
        if (now - asked in 0 until 500_000) return
        asked = now
        c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
    }

    /** Forgets old frames, but only up to a key frame, because the ones after it are useless without it. */
    private fun trim() {
        val old = samples.last().time - ROOM
        val next = samples.indexOfLast { it.key && it.time <= old }
        if (next > 0) repeat(next) { samples.removeFirst() }
        if (samples.size > 900) samples.clear()
    }

    /** Cuts a clip around the frame time [at] (microseconds). [turn]: clockwise degrees to show it upright. */
    fun cut(at: Long, turn: Int, answer: CompletableFuture<LiveCut?>) = handler.post {
        val wish = Wish(at, turn, at + AFTER, answer)
        wishes += wish
        if (closed) grant(wish)
        // The camera may pause while it takes the photo; better a short clip than none.
        else handler.postDelayed({ if (wish in wishes) grant(wish) }, 2500)
    }

    private fun grant(wish: Wish) {
        wishes -= wish
        wish.answer.complete(
            try {
                write(wish)
            } catch (e: Exception) {
                Log.w("LumaCam", "live clip", e)
                null
            },
        )
    }

    private fun write(wish: Wish): LiveCut? {
        Log.i("LumaCam", "live: ${samples.size} frames kept, ${samples.count { it.key }} key, " +
            "${samples.firstOrNull()?.let { (it.time - wish.at) / 1000 }}..${samples.lastOrNull()?.let { (it.time - wish.at) / 1000 }} ms around the photo")
        val track = format ?: return null
        val from = samples.indexOfLast { it.key && it.time <= wish.at - BEFORE }.takeIf { it >= 0 } ?: samples.indexOfFirst { it.key }
        if (from < 0) return null
        val part = samples.drop(from).takeWhile { it.time <= wish.until + 50_000 }
        val start = part.first().time
        if (part.size < 3 || part.last().time - start < 200_000) return null
        val file = File(folder, "live_${System.nanoTime()}.mp4")
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            muxer.setOrientationHint(wish.turn)
            val id = muxer.addTrack(track)
            muxer.start()
            val info = MediaCodec.BufferInfo()
            for (s in part) {
                info.set(0, s.data.size, s.time - start, if (s.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(id, ByteBuffer.wrap(s.data), info)
            }
            muxer.stop()
        } catch (e: Exception) {
            file.delete()
            throw e
        } finally {
            muxer.release()
        }
        return LiveCut(file, (wish.at - start).coerceIn(0, part.last().time - start))
    }

    /** Call after the last frame was drawn. */
    fun close() = handler.post {
        if (closed) return@post
        wishes.toList().forEach(::grant)
        closed = true
        try {
            codec.stop()
        } catch (e: IllegalStateException) {
            Log.w("LumaCam", "live stop", e)
        }
        codec.release()
        surface.release()
        thread.quitSafely()
    }

    companion object {
        private const val BEFORE = 1_500_000L
        private const val AFTER = 1_200_000L
        private const val ROOM = 4_000_000L
    }
}
