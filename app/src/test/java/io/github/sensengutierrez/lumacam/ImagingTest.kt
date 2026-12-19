package io.github.sensengutierrez.lumacam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class ImagingTest {
    private fun texture(w: Int, h: Int, dx: Int, dy: Int, gain: Float) = ArrayPix(w, h).also {
        val big = java.util.Random(4).let { r -> FloatArray(64 * 64) { r.nextFloat() } }
        val plane = Plane(64, 64, big).blur(1)
        for (y in 0 until h) for (x in 0 until w) {
            val v = plane.at((x - dx + 60).coerceIn(0, 719), (y - dy + 60).coerceIn(0, 719), 720, 720)
                .let { t -> ((t - 0.5f) * 4 + 0.5f).coerceIn(0.05f, 0.95f) }
            val g = toSrgb(TO_LINEAR[(v * 255).toInt()] * gain) * 255
            it.px[y * w + x] = rgb(g, g, g)
        }
    }

    @Test fun hdrFindsHandShake() {
        val a = texture(600, 480, 0, 0, 1f)
        assertArrayEquals(intArrayOf(0, 0), Hdr.align(a, texture(600, 480, 0, 0, 0.25f)))
        val found = Hdr.align(a, texture(600, 480, 7, -5, 0.25f))
        assertEquals(7f, found[0].toFloat(), 1f)
        assertEquals(-5f, found[1].toFloat(), 1f)
    }

    @Test fun effectsStayInsideThePicture() {
        val out = FloatArray(4)
        for (fx in Fx.entries) for (zoom in listOf(0f, 0.5f, 1f)) for ((w, h) in listOf(300 to 400, 900 to 1600, 1600 to 900)) {
            val warp = Warp(fx, zoom, w, h)
            for (i in 0..20) for (j in 0..20) if (warp.map(i / 20f, j / 20f, out)) {
                assertTrue(out[0] in 0f..1f && out[1] in 0f..1f)
            }
            assertTrue(warp.map(0.5f, 0.5001f, out))
            if (fx == Fx.PLANET) assertTrue("ground is in the middle", out[1] > 0.99f)
        }
        assertFalse(Warp(Fx.FISHEYE, 1f, 300, 400).map(0.02f, 0.02f, out))
        // The middle of the scene stands on top of the planet.
        assertTrue(Warp(Fx.PLANET, 1f, 300, 400).map(0.5f, 0.3f, out))
        assertEquals(0.5f, out[0], 0.01f)
    }

    @Test fun portraitKeepsThePersonSharp() {
        val img = ArrayPix(400, 400, IntArray(160000) { if ((it % 400 / 4 + it / 400 / 4) % 2 == 0) rgb(230f, 230f, 230f) else rgb(20f, 20f, 20f) })
        val before = img.px.clone()
        Portrait.blurAround(img, Plane(40, 40, FloatArray(1600) { if (it % 40 < 20) 1f else 0f }), 1f)
        assertEquals(before[200 * 400 + 60], img.px[200 * 400 + 60])
        assertTrue(abs((img.px[200 * 400 + 340] and 255) - (img.px[200 * 400 + 344] and 255)) < 12)
    }

    @Test fun enhanceBrightensDarkAndKeepsGrey() {
        val dark = ArrayPix(200, 200, IntArray(40000) { val v = 20f + it % 200 * 0.2f; rgb(v, v, v) })
        val out = ArrayPix(200, 200)
        Enhance.apply(dark, out, Scene.NIGHT, null)
        val p = out.px[100 * 200 + 100]
        assertTrue(luma(p) > luma(dark.px[100 * 200 + 100]))
        assertEquals((p ushr 16 and 255).toFloat(), (p and 255).toFloat(), 2f)
    }

    @Test fun zoomPicksTheRightLens() {
        val p = ZoomPlan(0.62f, 1f, 8f, true)
        assertEquals(listOf(0.5f, 1f, 2f, 3f, 5f), p.stops)
        p.at(0.5f).let { assertTrue(it.useWide); assertEquals(1f, it.cameraRatio, 0.001f); assertEquals(1.24f, it.stretch, 0.001f) }
        p.at(0.8f).let { assertTrue(it.useWide); assertEquals(0.8f / 0.62f, it.cameraRatio, 0.001f); assertEquals(1f, it.stretch, 0f) }
        p.at(1f).let { assertFalse(it.useWide); assertEquals(1f, it.cameraRatio, 0f) }
        assertEquals(5f, p.at(9f).zoom, 0f)
        // Lenses stay put while recording.
        p.at(0.5f, lockedTo = false).let { assertFalse(it.useWide); assertEquals(1f, it.zoom, 0f); assertEquals(1f, it.stretch, 0f) }
        p.at(2f, lockedTo = true).let { assertTrue(it.useWide); assertEquals(2f / 0.62f, it.cameraRatio, 0.001f) }
        // A main camera that reaches the ultrawide by itself, and one without any ultrawide.
        ZoomPlan(null, 0.6f, 10f, true).at(0.5f).let { assertFalse(it.useWide); assertEquals(0.6f, it.cameraRatio, 0f); assertEquals(1.2f, it.stretch, 0.001f) }
        assertEquals(1f, ZoomPlan(null, 1f, 4f, true).min, 0f)
    }

    @Test fun halfZoomKeepsTheWholeView() {
        val out = FloatArray(4)
        val w = Warp(Fx.NONE, 1f, 300, 400, stretch = 1.2f)
        for (t in listOf(0f, 0.5f, 1f)) {
            assertTrue(w.map(t, t, out))
            assertEquals(t, out[0], 0.0001f)
        }
        w.map(0.55f, 0.5f, out)
        assertEquals(0.56f, out[0], 0.001f)
    }

    @Test fun maskDropsIslandsAndGuesses() {
        val w = 100
        fun mask(f: (Int, Int) -> Float) = Plane(w, w, FloatArray(w * w) { f(it % w, it / w) })
        val m = Masks.clean(mask { x, y -> if (x in 20..60 && y in 20..80) 0.97f else if (x in 90..93 && y in 5..8) 0.95f else 0.02f })!!
        assertTrue(m.v[50 * w + 40] > 0.9f)
        assertEquals(0f, m.v[6 * w + 91], 0f)
        assertTrue(Masks.clean(mask { _, _ -> 0.55f }) == null)
        assertTrue(Masks.clean(mask { x, y -> if (x < 5 && y < 5) 1f else 0f }) == null)
    }

    @Test fun focusSpotIsRoundAndCentred() {
        assertEquals(1f, Masks.focus(0.3f, 0.6f, 0.3f, 0.3f, 0.6f, 0.75f), 0f)
        assertEquals(0f, Masks.focus(0.3f, 0.6f, 0.2f, 0.95f, 0.05f, 0.75f), 0f)
        assertEquals(Masks.focus(0.5f, 0.5f, 0.3f, 0.8f, 0.5f, 0.75f), Masks.focus(0.5f, 0.5f, 0.3f, 0.5f, 0.5f + 0.3f * 0.75f, 0.75f), 0.001f)
    }

    @Test fun nightRemovesNoise() {
        val r = java.util.Random(2)
        fun shot() = ArrayPix(200, 200, IntArray(40000) {
            val v = (if (it % 200 < 100) 40f else 90f) + r.nextGaussian().toFloat() * 12
            rgb(v, v, v)
        })
        val base = shot()
        fun noise(p: ArrayPix) = (0 until 40000).filter { it % 200 in 20..80 }.map { (p.px[it] and 255) - 40.0 }.let { d -> kotlin.math.sqrt(d.sumOf { it * it } / d.size) }
        val before = noise(base)
        for (i in 1..5) Night.add(base, shot(), i)
        assertTrue("$before -> ${noise(base)}", noise(base) < before * 0.55)
    }

    @Test fun joinClosesGapsInsideTheSubject() {
        val w = 100
        val ring = Plane(w, w, FloatArray(w * w) { if (it % w in 20..70 && it / w in 20..70 && !(it % w in 40..48 && it / w in 40..48)) 1f else 0f })
        val m = Masks.join(ring, null)
        assertEquals(1f, m.v[44 * w + 44], 0f)
        assertEquals(0f, m.v[5 * w + 5], 0f)
    }

    @Test fun actionLensFillsTheFrame() {
        val out = FloatArray(4)
        for (u in listOf(0.001f, 0.5f, 0.999f)) for (v in listOf(0.001f, 0.5f, 0.999f)) assertTrue(Warp(Fx.ACTION, 1f, 1080, 1920).map(u, v, out))
    }

    @Test fun skinKeepsItsColour() {
        val face = rgb(170f, 125f, 105f)
        val src = ArrayPix(64, 64, IntArray(4096) { if (it % 64 < 32) face else rgb(40f, 45f, 50f) })
        val dst = ArrayPix(64, 64)
        Enhance.apply(src, dst, Scene.GENERAL, null, Enhance.phoneStyle(0.5f))
        fun sat(p: Int) = 1 - (p and 255) / (p ushr 16 and 255).toFloat()
        assertTrue("${sat(face)} -> ${sat(dst.px[32 * 64 + 12])}", sat(dst.px[32 * 64 + 12]) < sat(face) + 0.04f)
    }

    @Test fun sweepCoversTheCircleAndKeepsDirections() {
        // A red pole straight north in a grey world, seen while turning once around.
        val sweep = Sweep(0.8f, 1.07f, 720)
        for (i in 0 until 72) {
            val a = Math.toRadians(i * 5.0)
            val c = kotlin.math.cos(a).toFloat()
            val s = kotlin.math.sin(a).toFloat()
            val r = floatArrayOf(c, 0f, -s, -s, 0f, -c, 0f, 1f, 0f)
            val f = ArrayPix(150, 200, IntArray(30000) {
                val x = ((it % 150 + 0.5f) / 150 - 0.5f) * 1.6f
                val off = Math.toDegrees(a + kotlin.math.atan(x.toDouble()))
                val d = off - 360 * Math.round(off / 360)
                if (kotlin.math.abs(d) < 4) rgb(220f, 20f, 20f) else rgb(120f, 120f, 120f)
            })
            sweep.add(f, r)
        }
        assertEquals(1f, sweep.covered(), 0f)
        val p = sweep.finish()
        assertTrue(p.px[180 * 720 + 2] and 255 < 70)
        assertTrue(p.px[180 * 720 + 360] and 255 > 100)
        val out = ArrayPix(100, 100)
        Sweep.roll(p, out, 0f, tunnel = false)
        assertTrue("pole on top", out.px[8 * 100 + 50] and 255 < 80)
        Sweep.roll(p, out, 0f, tunnel = true)
        assertTrue("pole at the bottom", out.px[92 * 100 + 50] and 255 < 80)
    }

    @Test fun steadyVideoUndoesShaking() {
        fun turn(x: Double, y: Double, z: Double) = Quat.norm(floatArrayOf((x / 2).toFloat(), (y / 2).toFloat(), (z / 2).toFloat(), 1f))
        // Looking straight ahead with the phone upright; a fixed point in the world should hold still.
        val base = Quat.norm(floatArrayOf(0.7071f, 0f, 0f, 0.7071f))
        for (held in 0..3) {
            val s = Steadier()
            val f = 1.8f
            val target = Quat.matrix(base).let { m -> floatArrayOf(-m[2] + 0.1f * m[0], -m[5] + 0.1f * m[3], -m[8] + 0.1f * m[6]) }
            var moveReal = 0f
            var moveShown = 0f
            var before: FloatArray? = null
            for (i in 0 until 120) {
                val phone = Quat.norm(Quat.times(base, turn(0.02 * Math.sin(i * 0.9), 0.02 * Math.cos(i * 0.7), 0.015 * Math.sin(i * 1.1))))
                val h = s.frame(phone, 1_000_000_000L + i * 33_000_000L, held, f, 1f, 16f / 9, 0.86f, 0.6f)
                // Where the camera sees the point, in the upright picture.
                val cam = Quat.matrix(Quat.norm(Quat.times(phone, Quat.roll(-held * Math.PI / 2))))
                val d = FloatArray(3) { c -> cam[c] * target[0] + cam[3 + c] * target[1] + cam[6 + c] * target[2] }
                val real = floatArrayOf(f * d[0] / -d[2], f * d[1] / -d[2])
                // Find the output point that shows it.
                var x = real[0]
                var y = real[1]
                repeat(12) {
                    val w = h[6] * x + h[7] * y + h[8]
                    x += real[0] - (h[0] * x + h[1] * y + h[2]) / w
                    y += real[1] - (h[3] * x + h[4] * y + h[5]) / w
                }
                val now = floatArrayOf(real[0], real[1], x, y)
                before?.let { b ->
                    if (i > 40) {
                        moveReal += Math.hypot((now[0] - b[0]).toDouble(), (now[1] - b[1]).toDouble()).toFloat()
                        moveShown += Math.hypot((now[2] - b[2]).toDouble(), (now[3] - b[3]).toDouble()).toFloat()
                    }
                }
                before = now
            }
            assertTrue("held $held: $moveReal -> $moveShown", moveShown < moveReal * 0.25f)
        }
    }

    @Test fun flatPanoramaKeepsOnlyWhatWasSeen() {
        val sweep = Sweep(0.5f, 0.67f, 1440, 45f)
        for (i in 0..18) {
            if (i == 7 || i == 8 || i == 9) continue // turned too fast here
            val a = Math.toRadians(-20 + i * 5.0)
            val c = kotlin.math.cos(a).toFloat()
            val s = kotlin.math.sin(a).toFloat()
            sweep.add(ArrayPix(120, 160, IntArray(19200) { rgb(100f, 150f, 200f) }), floatArrayOf(c, 0f, -s, -s, 0f, -c, 0f, 1f, 0f))
        }
        val p = sweep.flat()!!
        assertTrue("${p.w} x ${p.h}", p.w in 360..440 && p.h in 180..290)
        assertTrue(p.px.all { it and 255 in 195..205 })
    }

    @Test fun thingsTouchingAPersonAreDropped() {
        val w = 120
        fun plane(f: (Int, Int) -> Boolean) = Plane(w, w, FloatArray(w * w) { if (f(it % w, it / w)) 1f else 0f })
        val person = plane { x, y -> x in 40..90 && y in 30..119 }
        val both = plane { x, y -> (x in 40..90 && y in 30..119) || (x in 22..40 && y in 40..56) }
        val m = Masks.combine(both, person)
        assertTrue(m.v[48 * w + 26] < 0.1f)
        assertTrue(m.v[80 * w + 60] > 0.9f)
        // Something large in their hands stays.
        val big = plane { x, y -> (x in 40..90 && y in 30..119) || (x in 5..40 && y in 40..80) }
        assertTrue(Masks.combine(big, person).v[60 * w + 20] > 0.9f)
    }

    @Test fun fineCutOutFollowsColours() {
        val w = 400
        val img = ArrayPix(w, w, IntArray(w * w) { if (it % w < 200) rgb(200f, 140f, 110f) else rgb(60f, 90f, 120f) })
        // The rough edge is blurred and 4 pixels off.
        val rough = Plane(100, 100, FloatArray(10000) { 1 - smooth(46f, 56f, (it % 100).toFloat()) })
        val m = Matte.refine(img, rough)
        val wrong = (0 until w * w).count { (m.v[it] > 0.5f) != (it % w < 200) }
        assertTrue("$wrong", wrong < w * 2)
    }

    @Test fun lensRepairLiftsCornersAndMatchesColour() {
        val g = LensFix.match(floatArrayOf(0.5f, 0.5f, 0.5f), floatArrayOf(0.45f, 0.5f, 0.48f))!!
        assertEquals(0.45f * g[0], 0.5f * g[1], 0.002f)
        assertEquals(0.48f * g[2], 0.5f * g[1], 0.002f)
        assertTrue(LensFix.match(floatArrayOf(0.5f, 0.5f, 0.5f), floatArrayOf(0.05f, 0.5f, 0.5f)) == null)
        assertEquals(1f, LensFix.lift(0.3f), 0f)
        assertTrue(LensFix.lift(0.95f) > 1.6f)
        assertEquals(LensFix.diagonal(300f, 400f), 250f, 0.01f)
        assertEquals(LensFix.diagonal(300f, 300f), 250f, 0.01f)
    }

    /** Something like a photo: soft shapes, hard edges and grain. */
    private fun scene(w: Int, h: Int, lean: Double = 0.0): ArrayPix {
        val rnd = java.util.Random(5)
        val c = kotlin.math.cos(Math.toRadians(lean))
        val s = kotlin.math.sin(Math.toRadians(lean))
        return ArrayPix(w, h, IntArray(w * h) {
            val x = it % w - w / 2
            val y = it / w - h / 2
            // Turned clockwise by [lean].
            val u = x * c + y * s
            val v = -x * s + y * c
            val shelf = if (Math.floorMod(v.toInt(), 170) < 12 || Math.floorMod(u.toInt(), 240) < 8) 60.0 else 150.0
            val l = shelf + 30 * kotlin.math.sin(u / 90) * kotlin.math.cos(v / 70) + rnd.nextGaussian() * 2
            rgb(l.toFloat(), (l * 0.9).toFloat(), (l * 0.8).toFloat())
        })
    }

    @Test fun hiddenMarkSurvivesShrinkingAndStaysUnseen() {
        val before = scene(2400, 1800)
        val marked = ArrayPix(before.w, before.h, before.px.clone())
        Mark.embed(marked, listOf(Mark.APP, Stampless.mine("secret")))
        val most = before.px.indices.maxOf { kotlin.math.abs((before.px[it] shr 8 and 255) - (marked.px[it] shr 8 and 255)) }
        assertTrue("change of $most", most <= 5)
        val small = Bands.shrink(marked, 1200)
        assertTrue(Mark.find(small, Mark.APP) > Mark.SURE)
        assertTrue(Mark.find(small, Stampless.mine("secret")) > Mark.SURE)
        assertTrue(Mark.find(small, Stampless.mine("guess")) < Mark.SURE)
        assertTrue(Mark.find(Bands.shrink(before, 1200), Mark.APP) < Mark.SURE)
    }

    private object Stampless { fun mine(code: String) = "own|$code" }

    @Test fun crookedLinesAreMeasured() {
        for (a in listOf(-7.0, -2.5, 0.0, 1.2, 5.0)) assertEquals(a.toFloat(), Level.lines(scene(900, 1200, a))!!, 0.4f)
        val rnd = java.util.Random(1)
        val noise = ArrayPix(600, 600, IntArray(360000) { rnd.nextInt(256).let { v -> rgb(v.toFloat(), v.toFloat(), v.toFloat()) } })
        assertEquals(null, Level.lines(noise))
    }

    @Test fun gravityDecidesWhatIsCrooked() {
        assertEquals(3f, Level.choose(3f, null), 0f)
        assertEquals(3.4f, Level.choose(3f, 3.4f), 0f)
        assertEquals(0f, Level.choose(25f, 4f), 0f) // held like that on purpose
        assertEquals(4f, Level.choose(null, 4f), 0f)
        assertEquals(0f, Level.choose(0.1f, 6f), 0f)
    }

    @Test fun livePhotoKeepsPictureAndClip() {
        val jpeg = byteArrayOf(-1, 0xD8.toByte(), -1, 0xE1.toByte(), 0, 8) + "Exif\u0000\u0000".toByteArray() + byteArrayOf(-1, 0xDB.toByte(), 0, 2, 7, 7, -1, 0xD9.toByte())
        val photo = File.createTempFile("live", ".jpg").apply { writeBytes(jpeg) }
        val clip = File.createTempFile("live", ".mp4").apply { writeBytes(ByteArray(5000) { it.toByte() }) }
        Motion.attach(photo, clip, 1_500_000)
        val all = photo.readBytes()
        assertEquals("Exif", String(all, 6, 4))
        assertTrue(String(all, Charsets.ISO_8859_1).contains("MotionPhotoPresentationTimestampUs=\"1500000\""))
        val back = File.createTempFile("live", ".out")
        assertTrue(Motion.extract(photo, back))
        assertTrue(clip.readBytes().contentEquals(back.readBytes()))
        listOf(photo, clip, back).forEach { it.delete() }
    }

    @Test fun handIsCutOutOfTheScreenBehindIt() {
        val w = 600
        val h = 800
        val rnd = java.util.Random(2)
        fun arm(x: Int, y: Int) = y > 300 && x in 220..380
        fun screen(x: Int, y: Int) = x in 60..540 && y in 120..560
        val img = ArrayPix(w, h, IntArray(w * h) {
            val x = it % w
            val y = it / w
            val k = rnd.nextGaussian().toFloat() * 4
            if (arm(x, y)) rgb(200 + k, 140 + k, 100 + k) else if (screen(x, y)) rgb(30 + k, 34 + k, 60 + k) else rgb(205 + k, 190 + k, 170 + k)
        })
        val both = Plane(w, h, FloatArray(w * h) { if (arm(it % w, it / w) || screen(it % w, it / w)) 1f else 0f })
        val cut = Hands.only(img, both, null, true)!!
        assertTrue(cut.at(300, 700, w, h) > 0.9f && cut.at(300, 340, w, h) > 0.9f)
        assertTrue(cut.at(100, 200, w, h) < 0.1f && cut.at(450, 400, w, h) < 0.1f && cut.at(100, 700, w, h) < 0.1f)
        // Nothing but the colour speaks for a hand: it could be a table leg.
        assertEquals(null, Hands.only(img, both, null, false))
    }

    /** What a phone with axes [r] sees of a world where red grows upwards and green to the right. */
    private fun view(r: FloatArray, tanX: Float, tanY: Float) = ArrayPix(150, 200, IntArray(30000) {
        val x = ((it % 150 + 0.5f) / 150 - 0.5f) * 2 * tanX
        val y = (0.5f - (it / 150 + 0.5f) / 200) * 2 * tanY
        val d = FloatArray(3) { k -> r[k * 3] * x + r[k * 3 + 1] * y - r[k * 3 + 2] }
        val l = kotlin.math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
        rgb(128 + 110 * d[2] / l, 128 + 110 * d[0] / l, 60f)
    })

    /** Phone looking [el] degrees up and [az] to the right, turned [roll] around its view. */
    private fun phone(az: Double, el: Double, roll: Double): FloatArray {
        fun m(a: Double, i: Int): FloatArray {
            val c = kotlin.math.cos(Math.toRadians(a)).toFloat()
            val s = kotlin.math.sin(Math.toRadians(a)).toFloat()
            return if (i == 0) floatArrayOf(1f, 0f, 0f, 0f, c, -s, 0f, s, c) else floatArrayOf(c, -s, 0f, s, c, 0f, 0f, 0f, 1f)
        }
        return Sweep.times(Sweep.times(m(-az, 2), m(90 + el, 0)), m(roll, 2))
    }

    @Test fun panoramaWorksInEveryDirection() {
        for (roll in listOf(0.0, 90.0)) {
            val around = Sweep(0.5f, 0.67f, 1440, 45f)
            for (i in -6..6) phone(i * 5.0, 0.0, roll).let { around.add(view(it, 0.5f, 0.67f), it) }
            check(around.flat()!!, wide = true)
            val up = Sweep(0.5f, 0.67f, 1440, 45f)
            val tip = Sweep.tipped(phone(0.0, 0.0, roll))
            for (i in -6..6) phone(0.0, i * 5.0, roll).let { up.add(view(it, 0.5f, 0.67f), Sweep.times(tip, it)) }
            check(Sweep.stand(up.flat()!!), wide = false)
        }
    }

    private fun check(p: ArrayPix, wide: Boolean) {
        fun red(x: Int, y: Int) = p.px[y * p.w + x] shr 16 and 255
        fun green(x: Int, y: Int) = p.px[y * p.w + x] shr 8 and 255
        val m = 6
        val text = "${p.w} x ${p.h}"
        assertTrue(text, p.w > 100 && p.h > 100)
        assertTrue("$text up", red(p.w / 2, m) > red(p.w / 2, p.h / 2) + 15 && red(p.w / 2, p.h / 2) > red(p.w / 2, p.h - m) + 15)
        assertTrue("$text right", green(p.w - m, p.h / 2) > green(p.w / 2, p.h / 2) + 15 && green(p.w / 2, p.h / 2) > green(m, p.h / 2) + 15)
        if (wide) assertTrue(text, p.w in 230..320)
    }

    @Test fun tapRemovesAndAddsOneThing() {
        val w = 400
        val rnd = java.util.Random(4)
        fun bottle(x: Int, y: Int) = x in 120..220 && y in 80..330
        fun cushion(x: Int, y: Int) = x in 221..340 && y in 180..330
        val img = ArrayPix(w, w, IntArray(w * w) {
            val x = it % w
            val y = it / w
            val k = rnd.nextGaussian().toFloat() * 4
            if (bottle(x, y)) rgb(40 + k, 140 + k, 150 + k) else if (cushion(x, y)) rgb(120 + k * 4, 100 + k * 4, 80 + k * 4) else rgb(210 + k, 200 + k, 190 + k)
        })
        val both = Plane(w, w, FloatArray(w * w) { if (bottle(it % w, it / w) || cushion(it % w, it / w)) 1f else 0f })
        val one = Pick.remove(img, both, 0.7f, 0.65f)!!
        assertTrue(one.at(170, 200, w, w) > 0.9f && one.at(280, 250, w, w) < 0.1f && one.at(50, 50, w, w) < 0.1f)
        val two = Pick.add(img, one, 0.7f, 0.65f)!!
        assertTrue(two.at(170, 200, w, w) > 0.9f && two.at(280, 250, w, w) > 0.9f && two.at(50, 50, w, w) < 0.1f)
    }

    @Test fun lampColourIsTakenOut() {
        val g = Studio.white(1000) { if (it % 3 == 0) rgb(40f, 110f, 120f) else rgb(235f, 210f, 180f) }
        val r = 235 * g[0]
        val b = 180 * g[2]
        assertTrue("$r $b", r - b < 20 && r - b > -10)
        val same = Studio.white(1000) { rgb(200f, 200f, 200f) }
        for (x in same) assertEquals(1f, x, 0.01f)
    }

    @Test fun backdropReplacesTheBackground() {
        val w = 300
        val img = ArrayPix(w, w, IntArray(w * w) { if (it % w in 100..200 && it / w in 60..240) rgb(30f, 120f, 130f) else rgb(150f, 110f, 80f) })
        val mask = Plane(w, w, FloatArray(w * w) { if (it % w in 100..200 && it / w in 60..240) 1f else 0f })
        Studio.place(img, Portrait.Cut(img, mask), 0xFFFAFAFA.toInt())
        assertTrue(img.px[10 * w + 10] and 255 > 240)
        assertEquals(130, img.px[150 * w + 150] and 255)
        assertTrue("shadow", (img.px[243 * w + 150] and 255) in 120..235)
    }

    @Test fun leftoverBackgroundIsTrimmedButThePaleSubjectStays() {
        val w = 480
        // A teal thing with a pale part on top, in front of a brown table; the cut took a piece of the table along.
        fun teal(x: Int, y: Int) = x in 150..330 && y in 180..400
        fun pale(x: Int, y: Int) = x in 210..270 && y in 110..179
        fun extra(x: Int, y: Int) = x in 331..365 && y in 260..330
        val img = ArrayPix(w, w, IntArray(w * w) {
            if (teal(it % w, it / w)) rgb(40f, 130f, 140f) else if (pale(it % w, it / w)) rgb(240f, 225f, 210f) else rgb(170f, 135f, 110f)
        })
        val cut = Studio.trim(img, Plane(w, w, FloatArray(w * w) { if (teal(it % w, it / w) || pale(it % w, it / w) || extra(it % w, it / w)) 1f else 0f }))
        assertTrue(cut.at(350, 295, w, w) < 0.2f)
        assertTrue(cut.at(240, 290, w, w) > 0.9f && cut.at(240, 140, w, w) > 0.9f && cut.at(160, 190, w, w) > 0.8f)
    }

    @Test fun anyPanoramaBendsIntoAWorld() {
        val pano = ArrayPix(900, 300, IntArray(270000) { if (it / 900 < 150) rgb(90f, 150f, 230f) else rgb(90f, 70f, 40f) })
        val out = ArrayPix(200, 200)
        Sweep.roll(Sweep.wrap(pano, 720), out, 0f, tunnel = false)
        assertTrue("ground in the middle", out.px[100 * 200 + 100] and 255 < 80)
        for (i in listOf(5 * 200 + 100, 100 * 200 + 5, 195 * 200 + 100, 100 * 200 + 195)) assertTrue("sky around", out.px[i] and 255 > 180)
    }

    @Test fun skyAndGroundFillTheWorld() {
        val tx = 0.75f
        val ty = 1f
        // Blue grows towards the sky, red to the east.
        fun look(r: FloatArray, dim: Float = 1f) = ArrayPix(150, 200, IntArray(30000) {
            val x = ((it % 150 + 0.5f) / 150 - 0.5f) * 2 * tx
            val y = (0.5f - (it / 150 + 0.5f) / 200) * 2 * ty
            val d = FloatArray(3) { k -> r[k * 3] * x + r[k * 3 + 1] * y - r[k * 3 + 2] }
            val l = kotlin.math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
            rgb((128 + 70 * d[0] / l) * dim, 100f * dim, (128 + 90 * d[2] / l) * dim)
        })
        val s = Sweep(tx, ty, 720)
        for (i in 0 until 72) if (i !in 30..33) phone(i * 5.0, 0.0, 0.0).let { s.add(look(it), it) } // a hasty spot
        phone(0.0, 89.0, 0.0).let { s.cap(look(it, 0.85f), it) }
        phone(0.0, -89.0, 0.0).let { s.cap(look(it), it) }
        val p = s.finish()
        fun at(az: Int, el: Int) = p.px[(90 - el) * p.h / 180 * p.w + az * p.w / 360]
        for (el in listOf(85, 70, 55, 0, -55, -70, -85)) for (az in listOf(10, 100, 190, 280)) {
            val want = 128 + 90 * kotlin.math.sin(Math.toRadians(el.toDouble()))
            assertEquals("blue at $az,$el", want, (at(az, el) and 255).toDouble(), 16.0)
            val east = 128 + 70 * kotlin.math.cos(Math.toRadians(el.toDouble())) * kotlin.math.sin(Math.toRadians(az.toDouble()))
            assertEquals("red at $az,$el", east, (at(az, el) shr 16 and 255).toDouble(), 18.0)
        }
    }

    @Test fun stickerKeepsOnlyTheSubject() {
        val w = 300
        val img = ArrayPix(w, w, IntArray(w * w) { if (it % w in 100..200 && it / w in 60..240) rgb(30f, 120f, 130f) else rgb(150f, 110f, 80f) })
        val mask = Plane(w, w, FloatArray(w * w) { if (it % w in 100..200 && it / w in 60..240) 1f else 0f })
        val s = Studio.sticker(img, mask)!!
        assertTrue("${s.w} x ${s.h}", s.w in 95..110 && s.h in 175..190)
        assertEquals(255, s.px[s.h / 2 * s.w + s.w / 2] ushr 24)
        assertEquals(120, s.px[s.h / 2 * s.w + s.w / 2] shr 8 and 255)
    }

    @Test fun skyTakesTheLightOfEachSide() {
        // A plain room, warm in the east and cool in the west; the picture of the ceiling has one colour only.
        fun paint(r: FloatArray, even: Boolean) = ArrayPix(150, 200, IntArray(30000) {
            val x = ((it % 150 + 0.5f) / 150 - 0.5f) * 1.5f
            val y = (0.5f - (it / 150 + 0.5f) / 200) * 2f
            val d = FloatArray(3) { k -> r[k * 3] * x + r[k * 3 + 1] * y - r[k * 3 + 2] }
            val side = if (even) 0f else d[0] / kotlin.math.hypot(d[0], d[1])
            rgb(160 + 30 * side, 160f, 160 - 30 * side)
        })
        val s = Sweep(0.75f, 1f, 720)
        for (i in 0 until 72) phone(i * 5.0, 0.0, 0.0).let { s.add(paint(it, false), it) }
        phone(0.0, 89.0, 0.0).let { s.cap(paint(it, true), it) }
        val p = s.finish()
        for (az in listOf(90, 270)) {
            val x = az * p.w / 360
            for (el in 30..60) {
                val a = p.px[(90 - el) * p.h / 180 * p.w + x] shr 16 and 255
                val b = p.px[(90 - el - 2) * p.h / 180 * p.w + x] shr 16 and 255
                assertTrue("step of ${a - b} at $az,$el", kotlin.math.abs(a - b) < 6)
            }
        }
        assertEquals(160.0, (p.px[2 * p.w + 90] shr 16 and 255).toDouble(), 8.0)
    }

    @Test fun gapsAreFoundAgain() {
        val s = Sweep(0.75f, 1f, 720)
        val grey = ArrayPix(60, 80, IntArray(4800) { rgb(90f, 90f, 90f) })
        for (i in 0 until 72) if (i !in 20..22) phone(i * 5.0, 0.0, 0.0).let { s.add(grey, it) }
        assertTrue("${s.gaps()}", s.gaps().isNotEmpty() && s.gaps().all { it in 19..23 })
        for (i in 20..22) phone(i * 5.0, 0.0, 0.0).let { s.add(grey, it) }
        assertTrue(s.gaps().isEmpty())
    }

    @Test fun peopleAreToldWhereToStand() {
        fun body(x: IntRange, y: IntRange) = Stand.of(Plane(120, 160, FloatArray(19200) { if (it % 120 in x && it / 120 in y) 1f else 0f }))
        assertEquals("Step into the picture", Stand.advice(body(1..0, 1..0)))
        assertEquals("Step back until your feet show", Stand.advice(body(40..80, 30..159)))
        assertEquals("Move to the middle", Stand.advice(body(0..30, 30..130)))
        assertEquals("Come a little closer", Stand.advice(body(55..65, 80..110)))
        assertEquals(Stand.GOOD, Stand.advice(body(40..80, 20..140)))
    }

    @Test fun theStickIsTakenOut() {
        val w = 200
        val h = 260
        fun inBody(x: Int, y: Int) = x in 60..140 && y in 40..259
        fun inStick(x: Int, y: Int) = x in 22..30 && y in 150..259
        fun inHand(x: Int, y: Int) = x in 20..60 && y in 130..149
        val cut = Plane(w, h, FloatArray(w * h) { if (inBody(it % w, it / w) || inStick(it % w, it / w) || inHand(it % w, it / w)) 1f else 0f })
        val person = Plane(w, h, FloatArray(w * h) { if (inBody(it % w, it / w) || inHand(it % w, it / w)) 1f else 0f })
        val out = Studio.unstick(cut, person)
        assertEquals(0f, out.v[220 * w + 26], 0.01f)
        assertEquals(1f, out.v[220 * w + 100], 0.01f)
        assertEquals(1f, out.v[140 * w + 40], 0.01f)
        // Legs that the person finder missed stay.
        val half = Plane(w, h, FloatArray(w * h) { if (inBody(it % w, it / w) && it / w < 160) 1f else 0f })
        assertEquals(1f, Studio.unstick(cut, half).v[240 * w + 100], 0.01f)
    }

    @Test fun theGlobeMatchesTheRolledPicture() {
        // One red spot in the panorama must show where the globe says.
        val w = 720
        for (tunnel in listOf(false, true)) for ((az, el) in listOf(0 to 10, 40 to -20, 300 to 25)) {
            val pano = ArrayPix(w, 360, IntArray(w * 360) {
                val dx = Math.floorMod(it % w - az * 2 + 360, 720) - 360
                val dy = it / w - (90 - el) * 2
                if (dx * dx + dy * dy < 40) rgb(255f, 0f, 0f) else rgb(0f, 0f, 0f)
            })
            val out = ArrayPix(200, 250)
            Sweep.roll(pano, out, 0f, tunnel)
            var x = 0.0
            var y = 0.0
            var n = 0
            for (i in out.px.indices) if (out.px[i] shr 16 and 255 > 90) { x += i % 200; y += i / 200; n++ }
            val at = FloatArray(2)
            val globe = Globe(200, 250, tunnel)
            globe.spot(Math.toRadians(az.toDouble()).toFloat(), Math.toRadians(el.toDouble()).toFloat(), at, 0)
            assertTrue("$tunnel $az $el: $n", n > 0)
            assertEquals(at[0].toDouble(), x / n + 0.5, 1.5)
            assertEquals(at[1].toDouble(), y / n + 0.5, 1.5)
            assertEquals(el.toDouble(), Math.toDegrees(globe.direction(at[0], at[1])[1].toDouble()), 0.5)
        }
    }

    @Test fun cutOffBodiesRunOnToTheGround() {
        val w = 300
        val h = 400
        fun figure(y1: Int, x0: Int) = Figure.of(ArrayPix(200, y1 - 60, IntArray(200 * (y1 - 60)) { rgb(40f, 90f, 160f) }), x0, 60, w, h, FloatArray(3))
        val half = figure(400, 50)
        assertTrue(half.tail && half.cropped)
        val under = half.px.px[(half.px.h * 80 / 100) * 200 + 100]
        assertTrue("the shirt goes on", under ushr 24 > 200 && (under and 255) in 110..165)
        assertTrue("and ends", half.px.px[(half.px.h - 1) * 200 + 100] ushr 24 < 10)
        val whole = figure(340, 50)
        assertTrue(!whole.tail && !whole.cropped)
        val side = figure(340, 0)
        assertTrue(side.cropped && side.px.px[100 * 200] ushr 24 < 10 && side.px.px[100 * 200 + 199] ushr 24 == 255)
        // Upright at the top of a planet, and at the bottom of a tunnel.
        for (tunnel in listOf(false, true)) {
            val net = whole.net(Globe(2160, 2700, tunnel), whole.pose(tunnel))
            val c = Figure.COLS / 2
            val last = whole.rows * (Figure.COLS + 1) + c
            assertTrue("head above feet", net[2 * c + 1] < net[2 * last + 1])
            assertEquals(1080f, net[2 * c], 20f)
            assertTrue(if (tunnel) net[2 * c + 1] > 1350 else net[2 * last + 1] < 1350)
        }
    }

    @Test fun theFloorIsNoPartOfAPerson() {
        val w = 120
        val person = Plane(w, 160, FloatArray(w * 160) { if (it % w in 40..80 && it / w in 30..159) 1f else 0f })
        val floor = Plane(w, 160, FloatArray(w * 160) { if (person.v[it] > 0 || it / w > 90) 1f else 0f })
        val out = Studio.only(floor, person)
        assertTrue(out.v[140 * w + 10] < 0.1f && out.v[140 * w + 60] > 0.9f)
        val scrap = Plane(w, 160, person.v.clone()).also { for (i in 100..110) for (x in 100..110) it.v[i * w + x] = 1f }
        assertTrue(Studio.only(scrap, person).v[105 * w + 105] < 0.1f)
    }

    @Test fun lapseKeepsAnEvenBeat() {
        val rnd = java.util.Random(4)
        for (speed in listOf(2, 5, 10, 15, 30, 60)) for (fps in listOf(30, 24, 15)) {
            val l = Lapse(speed)
            val times = ArrayList<Long>()
            var mixed = 0
            var most = 0
            for (i in 0 until fps * speed * 4) {
                val now = 5_000_000_000L + i * 1_000_000_000L / fps + (rnd.nextGaussian() * 1_500_000).toLong()
                val step = l.step(now)
                if (step != Lapse.Step.SKIP) mixed++
                if (step == Lapse.Step.SHOW) { times += l.time; most = maxOf(most, mixed); mixed = 0 }
            }
            for ((a, b) in times.zipWithNext()) assertEquals("$speed x at $fps", Lapse.FRAME.toDouble(), (b - a).toDouble(), 2.0)
            assertTrue("$speed x at $fps: ${times.size}", times.size in 117..121)
            assertTrue("$speed x mixes $most", if (speed == 2) most in 1..3 else most in 2..14)
        }
    }

    @Test fun fastVideoIsSteadyToo() {
        // Breathing and swaying of somebody who holds the phone: slow, so ordinary steadying lets it through.
        fun walk(speed: Int, calm: Float): Double {
            val base = Quat.norm(floatArrayOf(0.7071f, 0f, 0f, 0.7071f))
            val s = Steadier()
            val f = 2.6f
            var before: FloatArray? = null
            var sum = 0.0
            var n = 0
            for (i in 0 until 60 * 30) {
                val t = i / 30.0
                val a = 0.022 * Math.sin(t * 1.3) + 0.012 * Math.sin(t * 2.9 + 1) + 0.004 * Math.sin(t * 17)
                val b = 0.018 * Math.cos(t * 1.1) + 0.010 * Math.sin(t * 3.7)
                val phone = Quat.norm(Quat.times(base, Quat.norm(floatArrayOf((a / 2).toFloat(), (b / 2).toFloat(), 0f, 1f))))
                val h = s.frame(phone, 1_000_000_000L + i * 33_333_333L, 0, f, 1f, 16f / 9, 0.74f, calm)
                // Where the world's straight ahead shows in the output: the shift of the window undoes the shift of the camera.
                val cam = Quat.matrix(phone)
                val w = Quat.matrix(base).let { floatArrayOf(-it[2], -it[5], -it[8]) }
                val d = FloatArray(3) { c -> cam[c] * w[0] + cam[3 + c] * w[1] + cam[6 + c] * w[2] }
                val now = floatArrayOf((f * d[0] / -d[2] - h[2]) / 0.74f, (f * d[1] / -d[2] - h[5]) / 0.74f)
                if (i % speed == 0) {
                    before?.let { if (i > 300) { sum += Math.hypot((now[0] - it[0]).toDouble(), (now[1] - it[1]).toDouble()); n++ } }
                    before = now
                }
            }
            return sum / n
        }
        for (speed in listOf(5, 10, 30)) {
            val old = walk(speed, 1.1f)
            val new = walk(speed, Lapse.calm(speed))
            println("-> $speed x: jump per picture $old, now $new")
            assertTrue(new < old * 0.6)
        }
    }

    @Test fun aTiltJoinsToOneBody() {
        // Coloured bands by height and stripes by side, seen by a phone whose sensor is off by some degrees in between.
        val rnd = java.util.Random(7)
        val tile = IntArray(4096) { rnd.nextInt(0xFFFFFF) }
        fun colour(side: Double, theta: Double): Int {
            val a = (side / 0.07 + 40).toInt()
            val b = (theta / 0.07 + 40).toInt()
            return tile[Math.floorMod(a * 131 + b * 17, 4096)]
        }
        fun shoot(r: FloatArray) = ArrayPix(180, 240, IntArray(180 * 240) {
            val x = ((it % 180 + 0.5) / 180 - 0.5) * 2 * 0.52
            val y = (0.5 - (it / 180 + 0.5) / 240) * 2 * 0.69
            val d = DoubleArray(3) { k -> r[k * 3] * x + r[k * 3 + 1] * y - r[k * 3 + 2] }
            val n = Math.hypot(d[1], d[2])
            colour(d[0] / n, Math.atan2(d[2], d[1]))
        })
        val s = BodyStrip(0.52f, 0.69f, 200f)
        for (i in 0..9) {
            val el = 8.0 - i * 6
            val real = phone(0.0, el, 0.0)
            // The hand moves: the picture is of something else than the sensor says.
            val told = phone(0.0, el + i * 0.6, 0.0)
            s.add(shoot(real), told)
        }
        val p = s.finish()!!
        assertTrue("${p.h}", p.h / 200f in 1.9f..2.4f)
        // Find where the strip begins and then compare all of it.
        var best = 0
        for (top in 300..900) {
            var hit = 0
            var all = 0
            for (y in 10 until p.h - 10 step 3) for (x in 30 until p.w - 30 step 5) {
                val c = colour((x + 0.5 - p.w / 2.0) / 200, top / 1000.0 - (y + 0.5) / 200)
                val q = p.px[y * p.w + x]
                all++
                if ((0..2).all { kotlin.math.abs((c shr 8 * it and 255) - (q shr 8 * it and 255)) < 50 }) hit++
            }
            best = maxOf(best, hit * 100 / all)
        }
        assertTrue("$best % agree", best > 60)
        assertEquals(0.0, Math.toDegrees(s.angle(phone(0.0, 0.0, 0.0)).toDouble()), 0.1)
        assertEquals(-40.0, Math.toDegrees(s.angle(phone(0.0, -40.0, 0.0)).toDouble()), 0.1)
    }

    @Test fun theFrontCameraLooksBack() {
        // The phone's back looks south and up, so its front looks north and down.
        val f = BodyStrip.front(phone(180.0, 30.0, 0.0))
        val n = phone(0.0, -30.0, 0.0)
        for (i in 0..8) assertEquals(n[i], f[i], 0.001f)
    }

    @Test fun wholeBodiesStandOnThePlanet() {
        val f = Figure.of(ArrayPix(300, 1000, IntArray(300000) { -1 }), 150, 20, 600, 1100, FloatArray(3), Arc(620f))
        assertTrue(!f.tail && !f.cropped)
        val c = Figure.COLS / 2
        val last = f.rows * (Figure.COLS + 1) + c
        val planet = f.net(Globe(2160, 2700, false), f.pose(false))
        assertTrue("head up at ${planet[2 * c + 1]}", planet[2 * c + 1] in 200f..800f)
        assertEquals("feet near the middle", 1350f, planet[2 * last + 1], 90f)
        val tunnel = f.net(Globe(2160, 2700, true), f.pose(true))
        assertTrue("head", tunnel[2 * c + 1] in 1500f..1900f)
        assertTrue("feet inside", tunnel[2 * last + 1] in 2300f..2700f)
    }

    @Test fun legsStayAndFloorsGo() {
        val w = 100
        val h = 200
        val person = Plane(w, h, FloatArray(w * h) { if (it % w in 25..75 && it / w in 20..120) 1f else 0f })
        fun found(floor: Boolean) = Plane(w, h, FloatArray(w * h) {
            val x = it % w
            val y = it / w
            if (person.v[it] > 0 || (x in 35..65 && y in 120..180) || (floor && y > 130)) 1f else 0f
        })
        assertEquals(1f, Studio.body(found(false), person).v[170 * w + 50], 0.1f)
        assertTrue(Studio.body(found(true), person).v[170 * w + 10] < 0.1f)
    }

    @Test fun aSelfieFromAboveGoesToTheMiddle() {
        // The front camera looking 60 degrees down: the bottom of the photo is nearly straight below.
        val r = BodyStrip.front(phone(0.0, 60.0, 0.0))
        val f = Figure.of(ArrayPix(400, 500, IntArray(200000) { -1 }), 100, 60, 600, 800, FloatArray(3), seen = Seen(r, 0.52f, 0.69f))
        assertTrue(!f.tail)
        val g = Globe(2160, 2700, false)
        val net = f.net(g, f.pose(false))
        val c = Figure.COLS / 2
        val last = f.rows * (Figure.COLS + 1) + c
        val head = g.fromCentre(net[2 * c], net[2 * c + 1])
        val feet = g.fromCentre(net[2 * last], net[2 * last + 1])
        assertTrue("feet $feet nearer the middle than the head $head", feet < head && feet < 0.25f && head < 0.7f)
        // Straight up from the middle, as a person standing on it.
        assertEquals(1080f, net[2 * c], 30f)
        assertTrue(net[2 * c + 1] < 1350)
        val t = Globe(2160, 2700, true)
        val tn = f.net(t, f.pose(true))
        assertTrue("in the tunnel the head shows", tn[2 * c + 1] in 1350f..2700f)
    }

    @Test fun anOrangeDarkWorldIsMadeNeutral() {
        val p = ArrayPix(400, 200, IntArray(80000) { rgb(118f + it % 7, 82f, 42f) })
        Sweep.balance(p)
        val q = p.px[100 * 400 + 5]
        val r = q shr 16 and 255
        val b = q and 255
        assertTrue("$r / $b", r - b < 45 && (r + b) / 2 > 70)
        val s = ArrayPix(360, 180, IntArray(64800) { if (it % 360 < 180) rgb(250f, 250f, 250f) else rgb(0f, 0f, 0f) })
        Sweep.soften(s)
        assertEquals(250, s.px[20 * 360 + 179] and 255)
        assertTrue((s.px[178 * 360 + 179] and 255) < 230)
    }

    @Test fun everyArtWorks() {
        val img = SampleScene.draw(300)
        val person = Plane(60, 80, FloatArray(4800) { if (it % 60 in 20..40 && it / 60 in 20..70) 1f else 0f })
        for (a in Art.values()) {
            val p = ArrayPix(img.w, img.h, img.px.clone())
            Art.apply(p, a, if (a.ai) person else null)
            if (a != Art.NONE) assertTrue("$a changed nothing", p.px.indices.count { p.px[it] != img.px[it] } > p.px.size / 4)
        }
        // A sketch of a plain wall is white paper.
        val wall = ArrayPix(100, 100, IntArray(10000) { rgb(120f, 120f, 120f) })
        Art.apply(wall, Art.PENCIL, null)
        assertTrue((wall.px[5050] shr 8 and 255) > 225)
        // Colour pop keeps the subject's colour only.
        val red = ArrayPix(60, 80, IntArray(4800) { rgb(220f, 40f, 40f) })
        Art.apply(red, Art.POP, person)
        assertTrue((red.px[45 * 60 + 30] shr 16 and 255) > 180 && (red.px[45 * 60 + 30] and 255) < 90)
        val grey = red.px[5 * 60 + 5]
        assertTrue(kotlin.math.abs((grey shr 16 and 255) - (grey and 255)) < 4)
    }

    @Test fun filmTextureIsGentleAndEven() {
        // A plain grey card: grain shows, but the average stays; corners get darker.
        val grey = ArrayPix(400, 300, IntArray(120000) { rgb(128f, 128f, 128f) })
        Film.apply(grey, Film.LIGHT)
        val mid = (140..160).flatMap { y -> (190..210).map { grey.px[y * 400 + it] shr 8 and 255 } }
        val mean = mid.average()
        val spread = kotlin.math.sqrt(mid.map { (it - mean) * (it - mean) }.average())
        assertEquals(128.0, mean, 2.5)
        assertTrue("grain $spread", spread in 1.5..9.0)
        assertTrue((grey.px[2 * 400 + 2] shr 8 and 255) < 112)
        // A small lamp in the dark gets a red glow; a big white wall does not get pink edges.
        val lamp = ArrayPix(400, 300, IntArray(120000) { val x = it % 400; val y = it / 400; if ((x - 200) * (x - 200) + (y - 150) * (y - 150) < 36) -1 else rgb(30f, 30f, 30f) })
        Film.apply(lamp, Film.LIGHT.let { Film.Level(0f, it.halo, 0f, 0f) })
        val q = lamp.px[150 * 400 + 207]
        assertTrue("glow ${(q shr 16 and 255)} ${(q and 255)}", (q shr 16 and 255) > 45 && (q shr 16 and 255) > (q and 255) + 10)
        val wall = ArrayPix(400, 300, IntArray(120000) { if (it % 400 < 200) -1 else rgb(60f, 60f, 60f) })
        Film.apply(wall, Film.Level(0f, 1f, 0f, 0f))
        val e = wall.px[150 * 400 + 206]
        assertTrue((e shr 16 and 255) - (e and 255) < 6)
    }

    @Test fun crispClearsHazeAndKeepsFlatAreasFlat() {
        // A hazy picture: greys from 60 to 200 with a soft edge in the middle.
        val img = ArrayPix(300, 200, IntArray(60000) { val x = it % 300; val v = 60f + 140f * ((x - 140) / 20f).coerceIn(0f, 1f); rgb(v, v, v) })
        Crisp.apply(img)
        val dark = img.px[100 * 300 + 40] and 255
        val light = img.px[100 * 300 + 260] and 255
        assertTrue("dark $dark light $light", dark < 50 && light > 215)
        // Flat parts stay flat: no noise is made.
        val a = img.px[100 * 300 + 30] and 255
        val b = img.px[150 * 300 + 60] and 255
        assertTrue(kotlin.math.abs(a - b) <= 2)
    }

    @Test fun worldFilmStartsAndEndsLikeThePhotos() {
        // A world with a different colour in every direction.
        val pano = ArrayPix(720, 360, IntArray(720 * 360) { val x = it % 720; val y = it / 720; rgb(x * 255f / 720, y * 255f / 360, ((x / 30 + y / 30) % 2) * 255f) })
        for ((t, tunnel) in listOf(0f to false, WorldMovie.SECONDS to true)) {
            val film = ArrayPix(160, 200)
            WorldMovie.draw(pano, WorldMovie.shot(t, 1.2f), film)
            val photo = ArrayPix(160, 200)
            // The film's yaw at the end has gone round 400 degrees.
            Sweep.roll(pano, photo, 1.2f + if (tunnel) Math.toRadians(400.0).toFloat() else 0f, tunnel)
            var off = 0L
            var n = 0
            for (i in film.px.indices) {
                val x = i % 160 - 80
                val y = i / 160 - 100
                if (x * x + y * y > 70 * 70) continue
                off += kotlin.math.abs((film.px[i] ushr 16 and 255) - (photo.px[i] ushr 16 and 255)) + kotlin.math.abs((film.px[i] ushr 8 and 255) - (photo.px[i] ushr 8 and 255))
                n++
            }
            assertTrue("t=$t off ${off / n}", off / n < 12)
        }
    }
}
