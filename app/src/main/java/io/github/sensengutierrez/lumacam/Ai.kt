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

    /** The main subject of a portrait, cleaned up, or null when neither finder is sure of one. */
    fun subject(small: Bitmap): Plane? {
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
        return Masks.join(subject, person)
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
