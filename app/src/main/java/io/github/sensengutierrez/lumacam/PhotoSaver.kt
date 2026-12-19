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
    /** Put a slightly crooked picture straight. [roll]: how far gravity says it leans clockwise, null when unknown. */
    val align: Boolean = false,
    val roll: Float? = null,
    val stamp: Stamp? = null,
    /** The person pointed at the subject, at [focusX], [focusY]. */
    val pointed: Boolean = false,
    /** Product photos: take out the colour of the lamps, and put a plain colour behind the subject. */
    val white: Boolean = false,
    val backdrop: Int? = null,
    /** A drawing or an AI effect over the finished photo. */
    val art: Art = Art.NONE,
    /** Grain, glow around lights, darker corners and crisper detail, like a film camera. */
    val film: Film.Level? = null,
) {
    /** Several equal shots to add together (the 0.5x lens in dim light). */
    var stack = false

    val plain get() = !align && !white && backdrop == null && (stamp == null || (!stamp.visible && stamp.codes.isEmpty())) && (lut == null || lutStrength <= 0f) && !enhance && blur == null && phoneStyle == null && !night && lens == null && fx == Fx.NONE && stretch <= 1.001f && art == Art.NONE && film == null
}

/** One exposure: the JPEG and its brightness relative to the normal shot. */
class Shot(val file: File, val ev: Float = 0f)

object PhotoSaver {
    val FOLDER = Environment.DIRECTORY_DCIM + "/LumaCam"

    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    /** Develops the shots and publishes the photo. Returns a remark for the person, or null when all went as asked. */
    @Throws(IOException::class)
    fun save(context: Context, shots: List<Shot>, recipe: Recipe, live: java.util.concurrent.Future<LiveCut?>? = null): String? {
        // Of shots added together, the sharpest leads: whatever moved is taken from it alone.
        val main = (if (recipe.stack && shots.size > 1) shots.maxByOrNull { sharpness(it.file) } else null)
            ?: shots.minByOrNull { kotlin.math.abs(it.ev) } ?: throw IOException("No photo")
        var remark: String? = null
        val taken = stamp()
        val clip = try {
            live?.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            null
        }
        // Galleries recognise live photos by this ending.
        val stamp = taken + if (clip != null) ".MP" else ""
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
            if (recipe.night || recipe.stack) {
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
            finish(done, recipe)
            write(done, main.file)
            done.recycle()
            ExifInterface(main.file).apply {
                keep.forEach { (tag, value) -> setAttribute(tag, value) }
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                saveAttributes()
            }
        }
        if (live != null && clip == null) remark = "Saved without the live clip"
        try {
            publish(context, main.file, "IMG_$stamp", clip)
        } finally {
            clip?.file?.delete()
        }
        return remark
    }

    /** The marks of origin go on last, at the final size. */
    private fun finish(b: Bitmap, recipe: Recipe) {
        finish(b, recipe.stamp ?: return)
    }

    fun finish(b: Bitmap, stamp: Stamp) {
        Mark.embed(BitmapPix(b), stamp.codes)
        stamp.draw(b)
    }

    fun savePanorama(context: Context, pix: ArrayPix, recipe: Recipe) {
        val raw = Bitmap.createBitmap(pix.w, pix.h, Bitmap.Config.ARGB_8888)
        raw.setPixels(pix.px, 0, pix.w, 0, 0, pix.w, pix.h)
        val (done, _) = develop(raw, recipe)
        finish(done, recipe)
        val file = File(context.cacheDir, "panorama.jpg")
        write(done, file)
        done.recycle()
        publish(context, file, "IMG_${stamp()}_panorama")
        file.delete()
    }

    /** A planet from a panorama that did not go all the way round. */
    fun planetFrom(context: Context, pano: Uri): Uri {
        val src = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver, pano)) { d, i, _ ->
            d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            val k = minOf(1f, 3200f / i.size.width)
            d.setTargetSize((i.size.width * k).toInt(), (i.size.height * k).toInt())
        }
        val flat = ArrayPix(src.width, src.height)
        BitmapPix(src).read(0, src.height, flat.px)
        src.recycle()
        val out = Bitmap.createBitmap(2160, 2700, Bitmap.Config.ARGB_8888)
        Sweep.roll(Sweep.wrap(flat), BitmapPix(out), 0f, tunnel = false)
        finish(out, Stamp.of(Prefs(context)))
        val file = File(context.cacheDir, "planet.jpg")
        write(out, file)
        out.recycle()
        return publish(context, file, "IMG_${stamp()}_planet").also { file.delete() }
    }

    /** Finishes a full turn: saves it rolled into a planet, as a tunnel, and as the flat panorama. */
    fun saveWorld(context: Context, sphere: ArrayPix, front: Float, recipe: Recipe, me: Figure? = null): Uri? {
        val stamp = stamp()
        Sweep.balance(sphere)
        if (me != null) Sweep.clearNadir(sphere)
        Sweep.soften(sphere)
        val raw = Bitmap.createBitmap(sphere.w, sphere.h, Bitmap.Config.ARGB_8888)
        raw.setPixels(sphere.px, 0, sphere.w, 0, 0, sphere.w, sphere.h)
        val (done, _) = develop(raw, recipe)
        done.getPixels(sphere.px, 0, sphere.w, 0, 0, sphere.w, sphere.h)
        // The whole world is kept for a film made from it later.
        try { WorldVideo.keep(context, stamp, sphere, front) } catch (e: Exception) { android.util.Log.w("LumaCam", "keep world", e) }
        val file = File(context.cacheDir, "world.jpg")
        fun keep(b: Bitmap, name: String): Uri {
            finish(b, recipe)
            write(b, file)
            return publish(context, file, name)
        }
        val sticker = me?.let { Cutter.Sticker(it) }
        var best: Uri? = null
        // Two pictures only: planet and tunnel, with the person in them when there is a selfie.
        fun both(out: Bitmap, tunnel: Boolean) {
            Sweep.roll(sphere, BitmapPix(out), front, tunnel)
            val name = "IMG_${stamp}_" + if (tunnel) "tunnel" else "planet"
            // The person stands on the planet only; the tunnel stays a clean view of the place.
            if (me == null || sticker == null || tunnel) {
                val uri = keep(out, name)
                if (!tunnel) best = uri
                return
            }
            sticker.suit(Cutter.mean(out))
            sticker.paintInto(android.graphics.Canvas(out), Globe(out.width, out.height, tunnel), me.pose(tunnel), shade = true)
            val uri = keep(out, name + "_me")
            if (!tunnel) best = uri
        }
        if (done !== raw) raw.recycle()
        done.recycle()
        val out = Bitmap.createBitmap(2160, 2700, Bitmap.Config.ARGB_8888)
        both(out, tunnel = true)
        both(out, tunnel = false)
        out.recycle()
        sticker?.recycle()
        file.delete()
        return best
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
            // The 0.5x camera's pictures come out hazy and soft.
            Crisp.apply(BitmapPix(img))
        }
        var lean = 0f
        if (recipe.align && recipe.fx == Fx.NONE) {
            lean = Level.choose(recipe.roll, Level.lines(Bands.shrink(BitmapPix(img), 640)))
            if (lean != 0f) img = straighten(img, lean)
        }
        var out = img
        var remark: String? = null
        val cutOut = (if (recipe.backdrop != null || (recipe.blur != null && recipe.blurByAi)) {
            Ai.subject(img, recipe.focusX.takeIf { recipe.pointed }, recipe.focusY.takeIf { recipe.pointed })
        } else null)
            ?.let { if (recipe.white || recipe.backdrop != null) Studio.trim(BitmapPix(img), it) else it }
            ?.let { if (recipe.backdrop != null) Studio.fillHoles(it) else it }
        if (recipe.white) BitmapPix(img).let { Studio.balance(it, Studio.white(it)) }
        val needAi = recipe.enhance || (recipe.blur != null && recipe.blurByAi)
        var person: Plane? = null
        var small: Bitmap? = null
        if (needAi) {
            small = small(img)
            if (recipe.enhance) person = Ai.person(small)
        }
        if (recipe.blur != null) {
            if (cutOut != null) Portrait.blurAround(BitmapPix(out), cutOut, recipe.blur)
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
        if (recipe.backdrop != null) {
            if (cutOut == null) remark = "No clear subject found, the background was kept"
            else BitmapPix(out).let { Studio.place(it, Portrait.Cut(it, cutOut), recipe.backdrop) }
        }
        if (recipe.art != Art.NONE) {
            val drawn = Painter.paint(out, recipe.art, cutOut)
            out.recycle()
            out = drawn
        }
        if (recipe.fx != Fx.NONE || recipe.stretch > 1.001f) {
            val pix = BitmapPix(out)
            val copy = ArrayPix(pix.w, pix.h)
            pix.read(0, pix.h, copy.px)
            Warp.apply(copy, pix, recipe.fx, recipe.zoomOut, recipe.spin, recipe.stretch, recipe.curve)
        }
        if (recipe.film != null && recipe.art == Art.NONE) {
            // A studio backdrop stays clean: no dark corners on it.
            val film = recipe.film.let { if (recipe.backdrop != null) Film.Level(it.grain * 0.5f, it.halo, 0f, it.detail) else it }
            Film.apply(BitmapPix(out), film)
        }
        if (lean != 0f) {
            val text = String.format(Locale.US, "straightened %.1f°", kotlin.math.abs(lean))
            remark = if (remark == null) text.replaceFirstChar(Char::uppercase) else "$remark, $text"
        }
        return out to remark
    }

    /** Turns [b] back by [lean] degrees and cuts off the empty corners. */
    private fun straighten(b: Bitmap, lean: Float): Bitmap {
        val k = Level.keeps(b.width, b.height, lean)
        val out = Bitmap.createBitmap((b.width * k).toInt(), (b.height * k).toInt(), Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(out).apply {
            translate(out.width / 2f, out.height / 2f)
            rotate(-lean)
            drawBitmap(b, -b.width / 2f, -b.height / 2f, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        }
        b.recycle()
        return out
    }

    /** How much fine detail a shot holds, from a small copy: shake and movement lower it. */
    fun sharpness(file: File): Double {
        val b = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 4 }) ?: return 0.0
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        b.recycle()
        fun l(i: Int) = (px[i] ushr 8 and 255).toDouble()
        var sum = 0.0
        for (y in 1 until h - 1 step 2) for (x in 1 until w - 1 step 2) {
            val i = y * w + x
            val d = 4 * l(i) - l(i - 1) - l(i + 1) - l(i - w) - l(i + w)
            sum += d * d
        }
        return sum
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

    fun publish(context: Context, jpeg: File, name: String = "IMG_${stamp()}", live: LiveCut? = null): Uri {
        sign(context, jpeg)
        if (live != null) Motion.attach(jpeg, live.file, live.at)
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

    fun publishVideo(context: Context, clip: File, name: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Storage is not available")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("Cannot write video")).use { out -> clip.inputStream().use { it.copyTo(out) } }
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    /** Writes the app and the author into the photo's details. */
    private fun sign(context: Context, jpeg: File) = try {
        val author = Prefs(context).author
        ExifInterface(jpeg).apply {
            setAttribute(ExifInterface.TAG_SOFTWARE, "LumaCam ${BuildConfig.VERSION_NAME}")
            if (author.isNotEmpty()) {
                setAttribute(ExifInterface.TAG_ARTIST, author)
                val year = SimpleDateFormat("yyyy", Locale.US).format(Date())
                setAttribute(ExifInterface.TAG_COPYRIGHT, "Copyright $year $author")
            }
            saveAttributes()
        }
    } catch (e: Exception) {
        android.util.Log.w("LumaCam", "photo details", e)
    }

    private val KEEP_TAGS = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_APERTURE_VALUE, ExifInterface.TAG_SHUTTER_SPEED_VALUE,
    )
}
