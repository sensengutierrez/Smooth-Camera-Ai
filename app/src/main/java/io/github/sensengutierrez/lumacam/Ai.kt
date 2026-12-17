package io.github.sensengutierrez.lumacam

import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.util.concurrent.TimeUnit

/** The two on-device neural networks: who is in the picture, and what kind of picture it is. Photos never leave the phone. */
object Ai {
    private val segmenter by lazy {
        Segmentation.getClient(
            SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build(),
        )
    }
    private val labeler by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.55f).build())
    }

    /** Finds whatever stands out - an object, a pet, a person. Comes with Google Play services and may be missing. */
    private val subjects by lazy {
        SubjectSegmentation.getClient(SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build())
    }

    /** Makes Play services fetch the subject finder if it has not yet, so that the first portrait need not wait. */
    fun warmUp() {
        try {
            val tiny = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            subjects.process(InputImage.fromBitmap(tiny, 0))
        } catch (e: RuntimeException) {
            Log.i("LumaCam", "subject finder: ${e.message}")
        }
    }

    /** False while Play services still has to fetch the subject finder, or when the phone cannot have it. */
    @Volatile var subjectsReady = false
        private set

    /**
     * The main subject of [img], cleaned up, or null when neither finder is sure of one. After a first look at the whole
     * picture (or the one at [u], [v], if the person pointed at it) the finders look again at the subject alone, which shows them its outline in more detail.
     */
    fun subject(img: Bitmap, u: Float? = null, v: Float? = null): Plane? {
        val all = everything(img)
        if (u == null || v == null) return all
        val part = all?.let { Pick.part(it, u, v) }
        if (part != null) return part
        // They pointed at something the finders did not see.
        return Pick.add(BitmapPix(img), Plane(1, 1), u, v) ?: all
    }

    /** The person in a picture joined by [BodyStrip]. */
    fun body(img: Bitmap): Plane? {
        if (pretend) return oval(384, 384 * img.height / img.width)
        val found = find(img)
        val person = person(scaled(img, 0, 0, img.width, img.height, 768))
        // Legs fill too little of the whole to be seen by it, so the lower part is looked at again by itself.
        val from = img.height * 2 / 5
        val low = person(scaled(img, 0, from, img.width, img.height - from, 768))
        if (person == null && low == null) return found
        val w = 384
        val h = 384 * img.height / img.width
        val cut = h * 2 / 5
        val all = Plane(w, h, FloatArray(w * h) {
            val x = it % w
            val y = it / w
            maxOf(person?.at(x, y, w, h) ?: 0f, if (y < cut) 0f else (low?.at(x, y - cut, w, h - cut) ?: 0f) * smooth(0f, h / 20f, (y - cut).toFloat()))
        })
        return Studio.body(found, all)
    }

    /** A person who takes a picture of themselves, without the [stick] that holds the phone. */
    fun whole(img: Bitmap, stick: Boolean): Plane? {
        if (pretend) return oval(384, 384 * img.height / img.width)
        val found = find(img)
        val person = person(scaled(img, 0, 0, img.width, img.height, 768)) ?: return found
        val mask = Studio.only(found, person)
        return if (stick) Studio.unstick(mask, person) else mask
    }

    /** Emulators do not get the subject finder; their tests make do with an oval in the middle. */
    var pretend = false
    fun oval(w: Int, h: Int) = Plane(w, h, FloatArray(w * h) {
        val x = (it % w - w / 2f) / (w * 0.3f)
        val y = (it / w - h / 2f) / (h * 0.3f)
        1 - smooth(0.96f, 1.04f, x * x + y * y)
    })

    private fun everything(img: Bitmap): Plane? {
        if (pretend) return oval(384, 384 * img.height / img.width)
        val found = find(img)
        val small = scaled(img, 0, 0, img.width, img.height, 768)
        val hand = try {
            if (faces(small)) null else {
                val words = Tasks.await(handLabeler.process(InputImage.fromBitmap(small, 0)), 15, TimeUnit.SECONDS).map { it.text }
                Log.i("LumaCam", "in the picture: $words")
                val sure = words.any { it in HAND }
                val where = found ?: if (sure) Plane(1, 1, floatArrayOf(1f)) else null
                where?.let { Hands.only(BitmapPix(img), it, person(small), sure) }
            }
        } catch (e: Exception) {
            Log.w("LumaCam", "hand", e)
            null
        }
        if (hand != null) Log.i("LumaCam", "cut out as a hand")
        return hand ?: found
    }

    private val handLabeler by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.35f).build())
    }
    private val faceFinder by lazy {
        com.google.mlkit.vision.face.FaceDetection.getClient(
            com.google.mlkit.vision.face.FaceDetectorOptions.Builder().setMinFaceSize(0.08f).build(),
        )
    }

    private fun faces(small: Bitmap) =
        Tasks.await(faceFinder.process(InputImage.fromBitmap(small, 0)), 15, TimeUnit.SECONDS).isNotEmpty()

    private val HAND = setOf("Hand", "Skin", "Flesh", "Nail", "Finger", "Arm", "Muscle", "Tattoo")

    private fun find(img: Bitmap): Plane? {
        val all = scaled(img, 0, 0, img.width, img.height, 768)
        val first = look(all) ?: return null
        val fw = first.w
        val fh = first.h
        var x0 = fw
        var y0 = fh
        var x1 = 0
        var y1 = 0
        for (i in first.v.indices) if (first.v[i] >= 0.4f) {
            x0 = minOf(x0, i % fw)
            x1 = maxOf(x1, i % fw)
            y0 = minOf(y0, i / fw)
            y1 = maxOf(y1, i / fw)
        }
        val mx = (x1 - x0) / 8 + 4
        val my = (y1 - y0) / 8 + 4
        x0 = maxOf(0, x0 - mx)
        y0 = maxOf(0, y0 - my)
        x1 = minOf(fw, x1 + mx)
        y1 = minOf(fh, y1 + my)
        val bw = x1 - x0
        val bh = y1 - y0
        if (bw < 16 || bh < 16 || bw.toFloat() * bh > 0.85f * fw * fh) return first
        val part = scaled(img, x0 * img.width / fw, y0 * img.height / fh, bw * img.width / fw, bh * img.height / fh, 1024)
        val second = look(part) ?: return first
        val before = Plane(second.w, second.h, FloatArray(second.v.size) {
            first.at(x0 * second.w / bw + it % second.w, y0 * second.h / bh + it / second.w, fw * second.w / bw, fh * second.h / bh)
        })
        // A second look that sees something else entirely is not a better one.
        if (Masks.overlap(before, second) < 0.8f) return first
        val k = minOf(1400f / maxOf(fw, fh), second.w.toFloat() / bw)
        val w = (fw * k).toInt()
        val h = (fh * k).toInt()
        val fx0 = x0 * k
        val fy0 = y0 * k
        val sw = (bw * k).toInt().coerceAtLeast(1)
        val sh = (bh * k).toInt().coerceAtLeast(1)
        return Plane(w, h, FloatArray(w * h) {
            val x = (it % w - fx0).toInt()
            val y = (it / w - fy0).toInt()
            if (x in 0 until sw && y in 0 until sh) second.at(x, y, sw, sh) else first.at(it % w, it / w, w, h)
        })
    }

    private fun scaled(img: Bitmap, x: Int, y: Int, w: Int, h: Int, size: Int): Bitmap {
        val ww = w.coerceIn(1, img.width - x)
        val hh = h.coerceIn(1, img.height - y)
        val k = size.toFloat() / maxOf(ww, hh)
        val m = android.graphics.Matrix().apply { setScale(minOf(k, 2f), minOf(k, 2f)) }
        return Bitmap.createBitmap(img, x, y, ww, hh, m, true)
    }

    private fun look(small: Bitmap): Plane? {
        val any = try {
            val result = Tasks.await(subjects.process(InputImage.fromBitmap(small, 0)), 12, TimeUnit.SECONDS)
            subjectsReady = true
            val buf = result.foregroundConfidenceMask
            if (buf == null) null else {
                buf.rewind()
                val plane = Plane(small.width, small.height)
                if (buf.remaining() == plane.v.size) plane.also { buf.get(it.v) } else null
            }
        } catch (e: Exception) {
            Log.i("LumaCam", "subject finder not available: ${e.message}")
            null
        }
        val person = person(small)?.let(Masks::clean)
        val subject = any?.let(Masks::clean) ?: return person
        return Masks.combine(subject, person)
    }

    /** Probability of "person" per pixel, or null when nobody is there. [small] must be upright. */
    fun person(small: Bitmap): Plane? {
        val mask = Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)), 15, TimeUnit.SECONDS)
        val buf = mask.buffer
        buf.rewind()
        val plane = Plane(mask.width, mask.height)
        buf.asFloatBuffer().get(plane.v)
        val covered = plane.v.count { it > 0.6f }.toFloat() / plane.v.size
        return if (covered > 0.015f) plane else null
    }

    fun labels(small: Bitmap): List<String> =
        Tasks.await(labeler.process(InputImage.fromBitmap(small, 0)), 15, TimeUnit.SECONDS)
            .sortedByDescending { it.confidence }.map { it.text }

    fun scene(labels: List<String>, hasPerson: Boolean, dark: Boolean): Scene {
        // The person finder alone can be fooled by round objects such as cups.
        val food = labels.take(4).any { it in FOOD }
        if (hasPerson && !food) return Scene.PEOPLE
        if (dark) return Scene.NIGHT
        for (l in labels) {
            if (l in FOOD) return Scene.FOOD
            if (l in NATURE) return Scene.NATURE
            if (l in TEXT) return Scene.TEXT
            if (l in PEOPLE) return Scene.PEOPLE
        }
        return Scene.GENERAL
    }

    private val FOOD = setOf("Food", "Dessert", "Cake", "Pizza", "Bread", "Fruit", "Vegetable", "Cuisine", "Fast food",
        "Meal", "Lunch", "Supper", "Cookie", "Coffee", "Juice", "Wine", "Cup", "Couscous", "Sushi", "Pho", "Hot dog", "Cheeseburger")
    private val NATURE = setOf("Plant", "Flower", "Sky", "Mountain", "Beach", "Forest", "Jungle", "Garden", "Petal", "Lake",
        "River", "Waterfall", "Cliff", "Branch", "Rock", "Field", "Park", "Sunset", "Cloud", "Leaf", "Desert", "Bird", "Roof")
    private val TEXT = setOf("Receipt", "Paper", "Whiteboard", "Newspaper", "Presentation", "Poster", "Menu", "Document")
    private val PEOPLE = setOf("Selfie", "Smile", "Person", "Skin", "Hair", "Eyelash", "Baby", "Fun", "Crowd", "Bride")
}
