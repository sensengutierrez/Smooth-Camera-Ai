package io.github.sensengutierrez.lumacam

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/** Photos and videos taken with LumaCam, newest first. Do not call on the main thread. */
object MediaRepo {
    data class Item(val uri: Uri, val name: String, val video: Boolean, val added: Long) {
        val live get() = !video && name.endsWith(".MP.jpg")
    }

    fun list(context: Context): List<Item> =
        (query(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false) +
            query(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)).sortedByDescending { it.added }

    fun latest(context: Context): Item? = list(context).firstOrNull()

    private fun query(context: Context, base: Uri, video: Boolean): List<Item> {
        val cols = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val out = ArrayList<Item>()
        context.contentResolver.query(
            base, cols, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
            arrayOf("${PhotoSaver.FOLDER}/%"), "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
        )?.use {
            while (it.moveToNext()) {
                out += Item(ContentUris.withAppendedId(base, it.getLong(0)), it.getString(1) ?: "", video, it.getLong(2))
            }
        }
        return out
    }
}
