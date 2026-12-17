package io.github.sensengutierrez.lumacam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BitmapPix(val bmp: Bitmap) : Pix {
    override val w get() = bmp.width
    override val h get() = bmp.height
    override fun read(y: Int, rows: Int, out: IntArray) = bmp.getPixels(out, 0, w, 0, y, w, rows)
    override fun write(y: Int, rows: Int, src: IntArray) = bmp.setPixels(src, 0, w, 0, y, w, rows)
}

/** Everything that was switched on when the shutter was pressed. */
class Recipe(
    val lut: CubeLut? = null,
    val lutStrength: Float = 1f,
    val enhance: Boolean = false,
    /** Background blur 0..1, or null for none. */
    val blur: Float? = null,
    /** True: the AI decides what stays sharp. False: the round spot at [focusX], [focusY] does. */
    val blurByAi: Boolean = true,
    val focusX: Float = 0.5f,
    val focusY: Float = 0.5f,
    val focusSize: Float = 0.4f,
    /** Clarity 0..1 of the iPhone-style look, or null for the camera's own look. */
    val phoneStyle: Float? = null,
    /** Also keep the picture as the camera made it, to compare with. */
    val keepNormal: Boolean = false,
    /** All shots have the same exposure and are averaged. */
    val night: Boolean = false,
    val fx: Fx = Fx.NONE,
    val curve: Float = 0.6f,
    val zoomOut: Float = 1f,
    val spin: Float = 0f,
    /** Above 1 for the 0.5x look. */
    val stretch: Float = 1f,
    /** Set for photos from the hidden ultrawide. */
    val lens: LensFix? = null,
) {
    val plain get() = (lut == null || lutStrength <= 0f) && !enhance && blur == null && phoneStyle == null && !night && lens == null && fx == Fx.NONE && stretch <= 1.001f
}

/** One exposure: the JPEG and its brightness relative to the normal shot. */
class Shot(val file: File, val ev: Float = 0f)

object PhotoSaver {
    val FOLDER = Environment.DIRECTORY_DCIM + "/LumaCam"

    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    /** Develops the shots and publishes the photo. Returns a remark for the person, or null when all went as asked. */
    @Throws(IOException::class)
    fun save(context: Context, shots: List<Shot>, recipe: Recipe): String? {
        val main = shots.minByOrNull { kotlin.math.abs(it.ev) } ?: throw IOException("No photo")
        var remark: String? = null
        val stamp = stamp()
        if (recipe.keepNormal) {
            if (recipe.lens == null) publish(context, main.file, "IMG_$stamp$NORMAL")
            else {
                // Even the plain copy needs the corners and colours of this lens put right.
                val plain = develop(upright(decode(main.file), ExifInterface(main.file)), Recipe(lens = recipe.lens)).first
                val file = File(context.cacheDir, "normal.jpg")
                write(plain, file)
                plain.recycle()
                publish(context, file, "IMG_$stamp$NORMAL")
                file.delete()
            }
        }
        if (shots.size > 1 || !recipe.plain) {
            val exif = ExifInterface(main.file)
            val keep = KEEP_TAGS.mapNotNull { tag -> exif.getAttribute(tag)?.let { tag to it } }
            val img = decode(main.file)
            if (recipe.night) {
                // One at a time: five full-size pictures would not fit in memory together.
                var count = 1
                for (shot in shots) {
                    if (shot === main) continue
                    val next = decode(shot.file)
                    if (next.width == img.width && next.height == img.height) {
                        Night.add(BitmapPix(img), BitmapPix(next), count)
                        count++
                    }
                    next.recycle()
                }
            }
            val under = shots.filter { it.ev < 0 }.minByOrNull { it.ev }
            val over = shots.filter { it.ev > 0 }.maxByOrNull { it.ev }
            if (under != null && over != null) {
                val u = decode(under.file)
                val o = decode(over.file)
                if (u.width == img.width && o.width == img.width && u.height == img.height && o.height == img.height) {
                    Hdr.fuse(BitmapPix(img), BitmapPix(u), under.ev, BitmapPix(o), over.ev)
                }
                u.recycle()
                o.recycle()
            }
            val upright = upright(img, exif)
            val (done, note) = develop(upright, recipe)
            remark = note
            write(done, main.file)
            done.recycle()
            ExifInterface(main.file).apply {
                keep.forEach { (tag, value) -> setAttribute(tag, value) }
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                saveAttributes()
            }
        }
        publish(context, main.file, "IMG_$stamp")
        return remark
    }

    fun savePanorama(context: Context, pix: ArrayPix, recipe: Recipe) {
        val raw = Bitmap.createBitmap(pix.w, pix.h, Bitmap.Config.ARGB_8888)
        raw.setPixels(pix.px, 0, pix.w, 0, 0, pix.w, pix.h)
        val (done, _) = develop(raw, recipe)
        val file = File(context.cacheDir, "panorama.jpg")
        write(done, file)
        done.recycle()
        publish(context, file, "IMG_${stamp()}_panorama")
        file.delete()
    }

    /** Finishes a full turn: saves it rolled into a planet, as a tunnel, and as the flat panorama. */
    fun saveWorld(context: Context, sphere: ArrayPix, front: Float, recipe: Recipe) {
        val stamp = stamp()
        val raw = Bitmap.createBitmap(sphere.w, sphere.h, Bitmap.Config.ARGB_8888)
        raw.setPixels(sphere.px, 0, sphere.w, 0, 0, sphere.w, sphere.h)
        val (done, _) = develop(raw, recipe)
        done.getPixels(sphere.px, 0, sphere.w, 0, 0, sphere.w, sphere.h)
        val file = File(context.cacheDir, "world.jpg")
        fun keep(b: Bitmap, name: String) {
            write(b, file)
            publish(context, file, name)
        }
        // The flat version without the filled-in top and bottom.
        val flat = Bitmap.createBitmap(done, 0, done.height / 4, done.width, done.height / 2)
        keep(flat, "IMG_${stamp}_panorama")
        flat.recycle()
        if (done !== flat) done.recycle()
        val out = Bitmap.createBitmap(2160, 2700, Bitmap.Config.ARGB_8888)
        Sweep.roll(sphere, BitmapPix(out), front, tunnel = true)
        keep(out, "IMG_${stamp}_tunnel")
        Sweep.roll(sphere, BitmapPix(out), front, tunnel = false)
        keep(out, "IMG_${stamp}_planet")
        out.recycle()
        file.delete()
    }

    /** Applies [recipe] to an upright picture. The returned bitmap may be [img] itself. */
    fun develop(input: Bitmap, recipe: Recipe): Pair<Bitmap, String?> {
        var img = input
        recipe.lens?.let { fix ->
            fix.repair(BitmapPix(img))
            val w = LensFix.cut(img.width, fix.crop)
            val h = LensFix.cut(img.height, fix.crop)
            val inner = Bitmap.createBitmap(img, (img.width - w) / 2, (img.height - h) / 2, w, h)
            if (inner !== img) {
                img.recycle()
                // Pictures cut from another one are not always writable.
                img = if (inner.isMutable) inner else inner.copy(Bitmap.Config.ARGB_8888, true).also { inner.recycle() }
            }
        }
        var out = img
        var remark: String? = null
        val needAi = recipe.enhance || (recipe.blur != null && recipe.blurByAi)
        var person: Plane? = null
        var small: Bitmap? = null
        if (needAi) {
            small = small(img)
            if (recipe.enhance) person = Ai.person(small)
        }
        if (recipe.blur != null) {
            val mask = if (recipe.blurByAi && small != null) Ai.subject(img) else null
            if (mask != null) Portrait.blurAround(BitmapPix(out), mask, recipe.blur)
            else {
                Portrait.blurOutside(BitmapPix(out), recipe.focusX, recipe.focusY, recipe.focusSize, recipe.blur)
                if (recipe.blurByAi) remark =
                    if (Ai.subjectsReady) "No clear subject, used the focus spot"
                    else "AI for things is not downloaded yet, used the focus spot"
            }
        }
        if (recipe.night || recipe.phoneStyle != null) {
            val dst = Bitmap.createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888)
            val amounts = recipe.phoneStyle?.let(Enhance::phoneStyle)
            Enhance.apply(BitmapPix(out), BitmapPix(dst), if (recipe.night) Scene.NIGHT else Scene.GENERAL, null, amounts)
            out.recycle()
            out = dst
        } else if (recipe.enhance && small != null) {
            val dst = Bitmap.createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888)
            val dark = Enhance.isDark(Bands.shrink(BitmapPix(small), 64))
            val scene = Ai.scene(Ai.labels(small), person != null, dark)
            Enhance.apply(BitmapPix(out), BitmapPix(dst), scene, person.takeIf { scene == Scene.PEOPLE })
            out.recycle()
            out = dst
            if (remark == null) remark = "Enhanced: ${scene.title}"
        }
        small?.recycle()
        val lut = recipe.lut
        if (lut != null && recipe.lutStrength > 0f) {
            val pix = BitmapPix(out)
            Bands.run(pix.h, 64, { IntArray(pix.w * 64) }) { buf, y, rows ->
                pix.read(y, rows, buf)
                lut.apply(buf, 0, rows * pix.w, recipe.lutStrength)
                pix.write(y, rows, buf)
            }
        }
        if (recipe.fx != Fx.NONE || recipe.stretch > 1.001f) {
            val pix = BitmapPix(out)
            val copy = ArrayPix(pix.w, pix.h)
            pix.read(0, pix.h, copy.px)
            Warp.apply(copy, pix, recipe.fx, recipe.zoomOut, recipe.spin, recipe.stretch, recipe.curve)
        }
        return out to remark
    }

    fun decode(file: File): Bitmap = BitmapFactory.decodeFile(
        file.path,
        BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        },
    ) ?: throw IOException("Cannot read photo")

    private fun small(b: Bitmap): Bitmap {
        val k = minOf(1f, 768f / maxOf(b.width, b.height))
        return Bitmap.createScaledBitmap(b, (b.width * k).toInt(), (b.height * k).toInt(), true)
            .let { if (it === b) b.copy(Bitmap.Config.ARGB_8888, false) else it }
    }

    fun upright(b: Bitmap, exif: ExifInterface): Bitmap {
        val deg = exif.rotationDegrees
        val flip = exif.isFlipped
        if (deg == 0 && !flip) return b
        val m = Matrix()
        if (flip) m.postScale(-1f, 1f)
        m.postRotate(deg.toFloat())
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, false)
        b.recycle()
        return if (r.isMutable) r else r.copy(Bitmap.Config.ARGB_8888, true).also { r.recycle() }
    }

    fun write(b: Bitmap, file: File) = file.outputStream().use {
        if (!b.compress(Bitmap.CompressFormat.JPEG, 96, it)) throw IOException("Cannot encode photo")
    }

    /** Ending of the name of an untouched copy; the gallery uses it to offer a comparison. */
    const val NORMAL = "_normal"

    fun publish(context: Context, jpeg: File, name: String = "IMG_${stamp()}"): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Storage is not available")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("Cannot write photo")).use { out ->
                jpeg.inputStream().use { it.copyTo(out) }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e as? IOException ?: IOException(e)
        }
        return uri
    }

    private val KEEP_TAGS = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_APERTURE_VALUE, ExifInterface.TAG_SHUTTER_SPEED_VALUE,
    )
}
