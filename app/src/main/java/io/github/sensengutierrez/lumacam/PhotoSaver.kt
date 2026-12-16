package io.github.sensengutierrez.lumacam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

object PhotoSaver {
    val FOLDER = Environment.DIRECTORY_DCIM + "/LumaCam"

    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    /** Applies [lut] (if any) to the captured JPEG and publishes it to the gallery. */
    @Throws(IOException::class)
    fun save(context: Context, jpeg: File, lut: CubeLut?, strength: Float): Uri {
        if (lut != null && strength > 0f) grade(jpeg, lut, strength)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "IMG_${stamp()}.jpg")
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

    private fun grade(file: File, lut: CubeLut, strength: Float) {
        val exif = ExifInterface(file)
        val keep = KEEP_TAGS.mapNotNull { tag -> exif.getAttribute(tag)?.let { tag to it } }
        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeFile(file.path, opts) ?: throw IOException("Cannot read photo")
        val w = bmp.width
        val h = bmp.height
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val band = 64
            val next = java.util.concurrent.atomic.AtomicInteger(0)
            val tasks = List(workers) {
                Callable {
                    val px = IntArray(w * band)
                    while (true) {
                        val y = next.getAndAdd(band)
                        if (y >= h) break
                        val rows = minOf(band, h - y)
                        bmp.getPixels(px, 0, w, 0, y, w, rows)
                        lut.apply(px, 0, w * rows, strength)
                        bmp.setPixels(px, 0, w, 0, y, w, rows)
                    }
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
            file.outputStream().use {
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 96, it)) throw IOException("Cannot encode photo")
            }
        } finally {
            pool.shutdown()
            bmp.recycle()
        }
        // Pixels were left unrotated, so the original orientation tag still applies.
        ExifInterface(file).apply {
            keep.forEach { (tag, value) -> setAttribute(tag, value) }
            saveAttributes()
        }
    }

    private val KEEP_TAGS = listOf(
        ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_APERTURE_VALUE, ExifInterface.TAG_SHUTTER_SPEED_VALUE,
    )
}
