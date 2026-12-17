package io.github.sensengutierrez.lumacam

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Live photos: an ordinary JPEG with a short MP4 behind it, described the way Google Photos and other galleries expect. */
object Motion {
    private const val XMP = "http://ns.adobe.com/xap/1.0/\u0000"

    /** Puts [clip] behind the picture in [jpeg]; [at] is the moment of the photo within the clip, in microseconds. */
    fun attach(jpeg: File, clip: File, at: Long) {
        val out = File(jpeg.path + ".live")
        val size = clip.length()
        out.outputStream().buffered().use { o ->
            o.write(withXmp(jpeg.readBytes(), xmp(size, at)))
            clip.inputStream().use { it.copyTo(o) }
        }
        if (!out.renameTo(jpeg)) throw IOException("Cannot write the live photo")
    }

    private fun xmp(size: Long, at: Long) = """<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="LumaCam"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description rdf:about="" xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" xmlns:Container="http://ns.google.com/photos/1.0/container/" xmlns:Item="http://ns.google.com/photos/1.0/container/item/" GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1" GCamera:MotionPhotoPresentationTimestampUs="$at" GCamera:MicroVideo="1" GCamera:MicroVideoVersion="1" GCamera:MicroVideoOffset="$size" GCamera:MicroVideoPresentationTimestampUs="$at"><Container:Directory><rdf:Seq><rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0" Item:Padding="0"/></rdf:li><rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$size" Item:Padding="0"/></rdf:li></rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"""

    /** [jpeg] with its XMP block replaced by [xmp], placed after the Exif block. */
    fun withXmp(jpeg: ByteArray, xmp: String): ByteArray {
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) throw IOException("Not a JPEG")
        val body = XMP.toByteArray(Charsets.ISO_8859_1) + xmp.toByteArray()
        val n = body.size + 2
        val block = byteArrayOf(-1, 0xE1.toByte(), (n shr 8).toByte(), n.toByte()) + body
        val out = java.io.ByteArrayOutputStream(jpeg.size + block.size)
        out.write(jpeg, 0, 2)
        var at = 2
        // Leading application blocks stay in front, except an older XMP.
        while (at + 4 <= jpeg.size && jpeg[at] == 0xFF.toByte() && (jpeg[at + 1].toInt() and 255).let { it == 0xE0 || it == 0xE1 }) {
            val len = 2 + ((jpeg[at + 2].toInt() and 255 shl 8) or (jpeg[at + 3].toInt() and 255))
            if (!isXmp(jpeg, at + 4)) out.write(jpeg, at, len)
            at += len
        }
        out.write(block)
        out.write(jpeg, at, jpeg.size - at)
        return out.toByteArray()
    }

    private fun isXmp(b: ByteArray, at: Int): Boolean =
        at + XMP.length <= b.size && XMP.indices.all { b[at + it] == XMP[it].code.toByte() }

    /** Size of the clip behind the picture whose first bytes are [head], or null for an ordinary photo. */
    fun clipSize(head: ByteArray): Long? {
        val text = String(head, Charsets.ISO_8859_1)
        return Regex("MicroVideoOffset=\"(\\d+)\"").find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }
    }

    /** Copies the clip out of [photo]; false when there is none. */
    fun extract(photo: File, to: File): Boolean = RandomAccessFile(photo, "r").use { f ->
        val head = ByteArray(minOf(262144L, f.length()).toInt())
        f.readFully(head)
        val size = clipSize(head) ?: return false
        if (size >= f.length()) return false
        f.seek(f.length() - size)
        to.outputStream().use { out ->
            val buf = ByteArray(65536)
            while (true) {
                val n = f.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
        true
    }
}
