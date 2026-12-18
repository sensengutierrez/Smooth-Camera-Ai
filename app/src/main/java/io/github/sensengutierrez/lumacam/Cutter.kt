package io.github.sensengutierrez.lumacam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import kotlin.math.PI

/** Cuts people out of photos and paints them into pictures. */
object Cutter {
    fun open(context: Context, uri: Uri, longest: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, i, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired = true
            val k = longest.toFloat() / maxOf(i.size.width, i.size.height)
            if (k < 1) d.setTargetSize((i.size.width * k).toInt(), (i.size.height * k).toInt())
        }

    /** Null when nobody is found. [me]: a person took a picture of themselves, perhaps on a [stick]. Takes seconds. */
    fun figure(context: Context, uri: Uri, me: Boolean, stick: Boolean, longest: Int, seen: Seen? = null): Figure? {
        val photo = open(context, uri, longest)
        // From one's own hand the legs are far and small; that finder looks at them by themselves.
        val mask = if (seen != null) Ai.body(photo) else if (me) Ai.whole(photo, stick) else Ai.subject(photo)
        val pix = ArrayPix(photo.width, photo.height)
        BitmapPix(photo).read(0, photo.height, pix.px)
        photo.recycle()
        if (mask == null) return null
        val at = IntArray(2)
        val cut = Studio.sticker(pix, mask, at) ?: return null
        return Figure.of(cut, at[0], at[1], pix.w, pix.h, Figure.behind(pix, mask), seen = seen)
    }

    /** The person in a picture joined by [BodyStrip]. Takes seconds. */
    fun figure(strip: ArrayPix, arc: Arc): Figure? {
        val photo = Bitmap.createBitmap(strip.px.also { for (i in it.indices) it[i] = it[i] or (255 shl 24) }, strip.w, strip.h, Bitmap.Config.ARGB_8888)
        val mask = Ai.body(photo)
        photo.recycle()
        if (mask == null) return null
        val at = IntArray(2)
        val cut = Studio.sticker(strip, mask, at) ?: return null
        return Figure.of(cut, at[0], at[1], strip.w, strip.h, Figure.behind(strip, mask), arc)
    }

    /** A figure ready to be painted again and again. */
    class Sticker(val figure: Figure) {
        val bmp: Bitmap = Bitmap.createBitmap(figure.px.px, figure.px.w, figure.px.h, Bitmap.Config.ARGB_8888)
        private val shadowAt = IntArray(2)
        private var shadow: Bitmap? = null
        private var flat: Bitmap? = null
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val dark = Paint(Paint.FILTER_BITMAP_FLAG).apply { color = 0xFF000000.toInt() }

        /** Takes a little of the light of the picture it goes into. */
        fun suit(mean: FloatArray) {
            val g = Figure.light(figure.around, mean)
            paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(g[0], g[1], g[2], 1f) })
        }

        private fun blurred(part: Float): Bitmap = bmp.extractAlpha(
            Paint().apply { maskFilter = BlurMaskFilter(bmp.height * part, BlurMaskFilter.Blur.NORMAL) }, shadowAt,
        )

        /** Upright, with [m] from its own pixels to the picture's. */
        fun paintFlat(c: Canvas, m: Matrix, scale: Float) {
            val s = shadow ?: blurred(1 / 28f).also { shadow = it }
            val under = Matrix().apply { setTranslate(shadowAt[0].toFloat(), shadowAt[1].toFloat()) }
            under.postConcat(m)
            under.postTranslate(bmp.height * scale * 0.012f, bmp.height * scale * 0.02f)
            dark.alpha = 80
            c.drawBitmap(s, under, dark)
            c.drawBitmap(bmp, m, paint)
        }

        /** Bent into a world, as if the world's camera had seen them. */
        fun paintInto(c: Canvas, globe: Globe, pose: Pose, shade: Boolean) {
            if (shade) {
                // The same net serves for the shadow: a soft copy of the same size, a little nearer to the ground.
                val s = flat ?: Bitmap.createBitmap(bmp.width / 4 + 1, bmp.height / 4 + 1, Bitmap.Config.ALPHA_8).also { small ->
                    val soft = blurred(1 / 22f)
                    Canvas(small).apply {
                        scale(small.width / bmp.width.toFloat(), small.height / bmp.height.toFloat())
                        drawBitmap(soft, shadowAt[0].toFloat(), shadowAt[1].toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))
                    }
                    soft.recycle()
                    shadow = null
                    flat = small
                }
                dark.alpha = 70
                c.drawBitmapMesh(s, Figure.COLS, figure.rows, figure.net(globe, pose, (2.5 * PI / 180).toFloat()), 0, null, 0, dark)
            }
            c.drawBitmapMesh(bmp, Figure.COLS, figure.rows, figure.net(globe, pose), 0, null, 0, paint)
        }

        fun recycle() {
            bmp.recycle()
            shadow?.recycle()
            flat?.recycle()
        }
    }

    /** Mean colour of a picture. */
    fun mean(b: Bitmap): FloatArray {
        val s = Bitmap.createScaledBitmap(b, 24, 30, true)
        val px = IntArray(720).also { s.getPixels(it, 0, 24, 0, 0, 24, 30) }
        if (s !== b) s.recycle()
        return FloatArray(3) { c -> px.sumOf { it ushr (16 - 8 * c) and 255 } / 720f }
    }

    /** Which world a file name promises: true a tunnel, false a planet, null an ordinary picture. */
    fun tunnel(name: String): Boolean? = if ("_tunnel" in name) true else if ("_planet" in name) false else null
}
