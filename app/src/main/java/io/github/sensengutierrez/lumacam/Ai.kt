package io.github.sensengutierrez.lumacam

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.segmentation.Segmentation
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
