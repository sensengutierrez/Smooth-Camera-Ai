package io.github.sensengutierrez.lumacam

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * LUTs live in exactly one folder: the app's own (visible to file managers and needing no permission),
 * or one the person picks in Settings. Looks bundled with the app are read-only. Do not call on the main thread.
 */
class LutStore(context: Context) {
    data class Item(val id: String, val name: String, val bundled: Boolean)

    private val app = context.applicationContext
    private val prefs = Prefs(app)
    private val resolver: ContentResolver get() = app.contentResolver

    @Suppress("DEPRECATION")
    private val defaultFolder: File
        get() {
            val base = app.externalMediaDirs.firstOrNull { it != null } ?: app.filesDir
            return File(base, "LUTs").apply { mkdirs() }
        }

    private val tree: Uri? get() = prefs.lutFolder?.let(Uri::parse)

    fun folderLabel(): String {
        val t = tree ?: return defaultFolder.path.substringAfter("/storage/emulated/0/")
        val id = DocumentsContract.getTreeDocumentId(t)
        return if (id.startsWith("primary:")) id.removePrefix("primary:").ifEmpty { "Internal storage" } else id
    }

    fun list(): List<Item> {
        val bundled = app.assets.list("luts").orEmpty().filter(::isCube).sorted()
            .map { Item("asset:$it", pretty(it), true) }
        return bundled + userFiles().sortedBy { it.lowercase() }.map { Item("user:$it", pretty(it), false) }
    }

    @Throws(IOException::class)
    fun load(id: String): CubeLut {
        val name = id.substringAfter(':')
        val stream = if (id.startsWith("asset:")) app.assets.open("luts/$name") else openUser(name)
        return stream.use { CubeLut.parse(it) }
    }

    /** Checks that [uri] is a usable LUT, then copies it into the LUT folder. Returns its id. */
    @Throws(IOException::class)
    fun import(uri: Uri): String {
        var name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "LUT.cube"
        name = name.replace(Regex("[^\\p{L}\\p{N}._ ()-]"), "_").trimStart('.')
        if (!isCube(name)) name += ".cube"
        val bytes = (resolver.openInputStream(uri) ?: throw IOException("Cannot open file")).use { readLimited(it) }
        CubeLut.parse(ByteArrayInputStream(bytes))
        return "user:" + writeUser(name, bytes)
    }

    fun delete(id: String): Boolean {
        if (!id.startsWith("user:")) return false
        val name = id.substringAfter(':')
        val t = tree ?: return File(defaultFolder, name).delete()
        val doc = treeFiles(t)[name] ?: return false
        return DocumentsContract.deleteDocument(resolver, doc)
    }

    /**
     * Switches the LUT folder ([folder] null = the app's own). LUTs in the app's own folder are moved along so that
     * nothing is left scattered; files in a folder the person picked are only ever copied, never removed.
     */
    @Throws(IOException::class)
    fun changeFolder(folder: Uri?): Int {
        val fromDefault = tree == null
        if (folder == tree) return 0
        val old = userFiles().associateWith { n -> openUser(n).use { readLimited(it) } }
        val previous = prefs.lutFolder
        prefs.lutFolder = folder?.toString()
        var moved = 0
        try {
            val existing = userFiles().toSet()
            for ((name, bytes) in old) {
                if (name !in existing) {
                    writeUser(name, bytes)
                    moved++
                }
            }
        } catch (e: Exception) {
            prefs.lutFolder = previous
            throw IOException("Cannot write to that folder", e)
        }
        if (fromDefault) {
            val now = userFiles().toSet()
            for ((name, bytes) in old) {
                val safe = name in now && openUser(name).use { readLimited(it) }.contentEquals(bytes)
                if (safe) File(defaultFolder, name).delete()
            }
        }
        return moved
    }

    private fun userFiles(): List<String> {
        val t = tree ?: return defaultFolder.list().orEmpty().filter(::isCube)
        return treeFiles(t).keys.toList()
    }

    private fun openUser(name: String): InputStream {
        val t = tree ?: return File(defaultFolder, name).inputStream()
        val doc = treeFiles(t)[name] ?: throw IOException("LUT not found: $name")
        return resolver.openInputStream(doc) ?: throw IOException("Cannot open $name")
    }

    private fun writeUser(name: String, bytes: ByteArray): String {
        val t = tree
        if (t == null) {
            File(defaultFolder, name).writeBytes(bytes)
            return name
        }
        val existing = treeFiles(t)[name]
        val doc = existing ?: DocumentsContract.createDocument(
            resolver,
            DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t)),
            "application/octet-stream", name,
        ) ?: throw IOException("Cannot create $name")
        (resolver.openOutputStream(doc, "wt") ?: throw IOException("Cannot write $name")).use { it.write(bytes) }
        return treeFiles(t).entries.firstOrNull { it.value == doc }?.key ?: name
    }

    private fun treeFiles(t: Uri): Map<String, Uri> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(t, DocumentsContract.getTreeDocumentId(t))
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        val out = LinkedHashMap<String, Uri>()
        try {
            resolver.query(children, cols, null, null, null)?.use {
                while (it.moveToNext()) {
                    val name = it.getString(1) ?: continue
                    if (isCube(name)) out[name] = DocumentsContract.buildDocumentUriUsingTree(t, it.getString(0))
                }
            }
        } catch (e: RuntimeException) {
            // The folder was deleted or its permission was revoked: behave as if it were empty.
            return emptyMap()
        }
        return out
    }

    private fun readLimited(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            out.write(buf, 0, n)
            if (out.size() > 40 * 1024 * 1024) throw IOException("File is too large")
        }
    }

    private fun isCube(name: String) = name.endsWith(".cube", ignoreCase = true)
    private fun pretty(name: String) = name.dropLast(5).replace('_', ' ').trim()
}
