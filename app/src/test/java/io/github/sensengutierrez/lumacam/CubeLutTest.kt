package io.github.sensengutierrez.lumacam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.math.abs

class CubeLutTest {
    private fun cube(n: Int, head: String = "", f: (Float, Float, Float) -> Triple<Float, Float, Float>): String {
        val sb = StringBuilder("TITLE \"Test\"\nLUT_3D_SIZE $n\n$head\n")
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val m = (n - 1).toFloat()
            val (x, y, z) = f(r / m, g / m, b / m)
            sb.append("$x $y $z\n")
        }
        return sb.toString()
    }

    private fun parse(s: String) = CubeLut.parse(s.byteInputStream())
    private fun argb(r: Int, g: Int, b: Int) = (255 shl 24) or (r shl 16) or (g shl 8) or b

    @Test fun identityKeepsColours() {
        val lut = parse(cube(17) { r, g, b -> Triple(r, g, b) })
        assertEquals("Test", lut.title)
        val px = IntArray(4096) { argb(it and 255, it * 7 and 255, it * 13 and 255) }
        val before = px.clone()
        lut.apply(px, 0, px.size, 1f)
        for (i in px.indices) for (s in intArrayOf(0, 8, 16)) {
            assertTrue(abs((px[i] ushr s and 255) - (before[i] ushr s and 255)) <= 1)
        }
    }

    @Test fun channelOrderIsRedFastest() {
        val lut = parse(cube(5) { r, g, b -> Triple(b, r, g) })
        val px = intArrayOf(argb(200, 100, 20))
        lut.apply(px, 0, 1, 1f)
        assertEquals(argb(20, 200, 100), px[0])
    }

    @Test fun strengthBlends() {
        val lut = parse(cube(2) { _, _, _ -> Triple(0f, 0f, 0f) })
        val px = intArrayOf(argb(200, 100, 50))
        lut.apply(px, 0, 1, 0.5f)
        assertEquals(argb(100, 50, 25), px[0])
        lut.apply(px, 0, 1, 0f)
        assertEquals(argb(100, 50, 25), px[0])
    }

    @Test fun rejectsBadFiles() {
        assertThrows(IOException::class.java) { parse("hello") }
        assertThrows(IOException::class.java) { parse("LUT_3D_SIZE 2\n0 0 0\n") }
        assertThrows(IOException::class.java) { parse("LUT_1D_SIZE 2\n0 0 0\n1 1 1\n") }
        assertThrows(IOException::class.java) { parse("LUT_3D_SIZE 9999\n") }
    }

    @Test fun bundledLutsAreValid() {
        val files = File("src/main/assets/luts").listFiles().orEmpty()
        assertTrue(files.isNotEmpty())
        for (f in files) assertEquals(33, f.inputStream().use { CubeLut.parse(it) }.size)
    }
}
