package io.github.sensengutierrez.lumacam

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

class ViewerActivity : ComponentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private var items = emptyList<MediaRepo.Item>()
    private var at = 0
    private var scale = 1f
    private lateinit var image: ImageView
    private lateinit var video: VideoView
    private lateinit var title: TextView
    private lateinit var older: TextView
    private lateinit var newer: TextView
    private lateinit var enhance: TextView
    private lateinit var browse: View
    private lateinit var compareNormal: TextView
    private lateinit var focusBtn: TextView
    private lateinit var liveBtn: TextView
    private lateinit var turnBtn: TextView
    private lateinit var worldBtn: TextView
    private lateinit var addBtn: TextView
    private var normal: Bitmap? = null
    private lateinit var review: android.widget.LinearLayout
    private var before: Bitmap? = null
    private var after: Bitmap? = null
    private var enhanced: File? = null

    private val systemDelete = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode == RESULT_OK) removed()
    }

    private val focusResult = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.getStringExtra("uri") ?: return@registerForActivityResult
        io.execute {
            val list = MediaRepo.list(this)
            runOnUiThread {
                items = list
                show(list.indexOfFirst { it.uri.toString() == uri }.coerceAtLeast(0))
            }
        }
    }

    private fun addMe() {
        val item = items.getOrNull(at) ?: return
        if (busy || item.video) return
        focusResult.launch(Intent(this, AddActivity::class.java).putExtra("uri", item.uri.toString()).putExtra("name", item.name))
    }

    private lateinit var artBtn: TextView
    private lateinit var filmBtn: TextView

    private fun openArt() {
        val item = items.getOrNull(at) ?: return
        if (busy || item.video) return
        val twin = items.firstOrNull { it.name == item.name.removeSuffix(".jpg") + PhotoSaver.NORMAL + ".jpg" }
        focusResult.launch(Intent(this, ArtActivity::class.java).putExtra("uri", item.uri.toString()).putExtra("twin", twin?.uri?.toString()))
    }

    private fun openFocus() {
        val item = items.getOrNull(at) ?: return
        if (busy || item.video) return
        val twin = items.firstOrNull { it.name == item.name.removeSuffix(".jpg") + PhotoSaver.NORMAL + ".jpg" }
        focusResult.launch(
            Intent(this, FocusActivity::class.java).putExtra("uri", item.uri.toString()).putExtra("twin", twin?.uri?.toString()),
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column().apply { fitsSystemWindows = true; setBackgroundColor(INK) }
        val top = row().apply { setPadding(dp(8), dp(4), dp(16), dp(4)) }
        title = label("", 13f, MUTED).apply { maxLines = 1 }
        top.addView(pill("Back") { finish() }, lp(WRAP, dp(44), margin = dp(3)))
        top.addView(title, lp(0, WRAP, 1f).apply { marginStart = dp(12) })
        root.addView(top, lp(MATCH, WRAP))

        val stage = FrameLayout(this)
        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener { zoom() }
            setOnLongClickListener { playLive(); items.getOrNull(at)?.live == true }
        }
        video = VideoView(this).apply {
            setMediaController(MediaController(this@ViewerActivity))
            setOnErrorListener { _, _, _ -> toast("This video cannot be played"); true }
        }
        stage.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        stage.addView(video, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        root.addView(stage, lp(MATCH, 0, 1f))

        val bottom = row().apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(8), dp(8), dp(12)) }
        newer = pill("‹ Newer") { show(at - 1) }
        older = pill("Older ›") { show(at + 1) }
        enhance = pill("✦ Enhance") { enhance() }.apply { highlight(true) }
        compareNormal = pill("Hold: normal") {}.apply { visibility = View.GONE }
        compareNormal.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                normal?.let(image::setImageBitmap)
                compareNormal.text = "Normal photo"
            }
            if (e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) {
                image.setImageBitmap(before)
                compareNormal.text = "Hold: normal"
                v.performClick()
            }
            true
        }
        val tools = row().apply { gravity = Gravity.CENTER }
        tools.addView(compareNormal, lp(WRAP, dp(44), margin = dp(3)))
        focusBtn = pill("◎ Edit") { openFocus() }.apply { highlight(true) }
        tools.addView(focusBtn, lp(WRAP, dp(44), margin = dp(3)))
        liveBtn = pill("◉ Play live") { playLive() }.apply { visibility = View.GONE }
        tools.addView(enhance, lp(WRAP, dp(44), margin = dp(3)))
        val more = row().apply { gravity = Gravity.CENTER }
        turnBtn = pill("↻ Rotate") { turn() }
        worldBtn = pill("◍ Make world") { makeWorld() }.apply { highlight(true); visibility = View.GONE }
        addBtn = pill("+ Add me") { addMe() }
        artBtn = pill("✎ Art") { openArt() }
        filmBtn = pill("▶ World video") { makeFilm() }.apply { highlight(true); visibility = View.GONE }
        for (v in listOf(turnBtn, liveBtn, worldBtn, addBtn, artBtn)) more.addView(v, lp(WRAP, dp(44), margin = dp(3)))
        // The film gets the row with Edit and Enhance, where there is room.
        tools.addView(filmBtn, lp(WRAP, dp(44), margin = dp(3)))
        root.addView(more, lp(MATCH, WRAP).apply { topMargin = dp(6) })
        root.addView(tools, lp(MATCH, WRAP))
        for (v in listOf(newer, pill("Share") { share() }, pill("Delete") { confirmDelete() }, older)) {
            bottom.addView(v, lp(0, dp(48), 1f, dp(3)))
        }
        root.addView(bottom, lp(MATCH, WRAP))
        browse = bottom
        review = row().apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(12))
            visibility = View.GONE
        }
        val compare = pill("Hold: before") {}
        compare.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_DOWN) image.setImageBitmap(before)
            if (e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) {
                image.setImageBitmap(after)
                v.performClick()
            }
            true
        }
        for (v in listOf(pill("Discard") { endReview() }, compare, pill("Save copy") { saveEnhanced() })) {
            review.addView(v, lp(0, dp(48), 1f, dp(3)))
        }
        root.addView(review, lp(MATCH, WRAP))
        setContentView(root)

        val start = savedInstanceState?.getString("uri") ?: intent.getStringExtra("uri")
        io.execute {
            val list = MediaRepo.list(this)
            runOnUiThread {
                items = list
                if (list.isEmpty()) finish() else show(list.indexOfFirst { it.uri.toString() == start }.coerceAtLeast(0))
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        items.getOrNull(at)?.let { out.putString("uri", it.uri.toString()) }
    }

    private fun show(index: Int) {
        if (index !in items.indices || busy) return
        enhance.visibility = if (items[index].video) View.GONE else View.VISIBLE
        focusBtn.visibility = enhance.visibility
        liveBtn.visibility = if (items[index].live) View.VISIBLE else View.GONE
        video.setOnCompletionListener(null)
        turnBtn.visibility = enhance.visibility
        addBtn.visibility = enhance.visibility
        artBtn.visibility = enhance.visibility
        worldBtn.visibility = if (items[index].name.endsWith("_panorama.jpg")) View.VISIBLE else View.GONE
        filmBtn.visibility = if (!items[index].video && WorldVideo.has(this, items[index].name)) View.VISIBLE else View.GONE
        at = index
        val item = items[index]
        normal = null
        compareNormal.visibility = View.GONE
        title.text = item.name
        newer.alpha = if (index > 0) 1f else 0.35f
        older.alpha = if (index < items.size - 1) 1f else 0.35f
        video.stopPlayback()
        image.setImageDrawable(null)
        scale = 1f
        image.scaleX = 1f
        image.scaleY = 1f
        image.visibility = if (item.video) View.GONE else View.VISIBLE
        video.visibility = if (item.video) View.VISIBLE else View.GONE
        if (item.video) {
            video.setVideoURI(item.uri)
            video.setOnPreparedListener { video.start() }
        } else {
            io.execute { loadPhoto(item.uri) }
        }
    }

    /** Turns the photo a quarter to the right and keeps it that way. The untouched twin turns with it. */
    private fun turn() {
        val item = items.getOrNull(at) ?: return
        if (busy || item.video || video.visibility == View.VISIBLE) return
        busy = true
        val twin = items.firstOrNull { it.name == item.name.removeSuffix(".jpg") + PhotoSaver.NORMAL + ".jpg" }
        io.execute {
            fun quarter(uri: Uri) = (contentResolver.openFileDescriptor(uri, "rw") ?: throw IOException("cannot open")).use {
                ExifInterface(it.fileDescriptor).apply {
                    // Files without this note count as upright.
                    if (getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) == 0) setAttribute(ExifInterface.TAG_ORIENTATION, "1")
                    rotate(90)
                    saveAttributes()
                }
            }
            val problem = try {
                quarter(item.uri)
                twin?.let { quarter(it.uri) }
                null
            } catch (e: SecurityException) {
                "Android only lets LumaCam turn photos taken since it was installed"
            } catch (e: Exception) {
                "Could not turn this photo: ${e.message}"
            }
            runOnUiThread {
                busy = false
                if (isDestroyed) return@runOnUiThread
                if (problem != null) toast(problem) else {
                    toast("Rotated and saved")
                    show(at)
                }
            }
        }
    }

    /** A film like a 360 camera's, from the world behind this planet or tunnel. */
    private fun makeFilm() {
        val item = items.getOrNull(at) ?: return
        if (busy) return
        busy = true
        filmBtn.text = "Making video…"
        io.execute {
            val clip = File(cacheDir, "world_film.mp4")
            var problem: String? = null
            val uri = try {
                if (WorldVideo.make(applicationContext, item.name, clip) { pc -> runOnUiThread { filmBtn.text = "Making video $pc%" } })
                    PhotoSaver.publishVideo(applicationContext, clip, "VID_${WorldVideo.stampOf(item.name)}_world")
                else null
            } catch (e: Throwable) {
                android.util.Log.e("LumaCam", "world film", e)
                problem = e.message ?: e.javaClass.simpleName
                null
            } finally {
                clip.delete()
            }
            val list = MediaRepo.list(this)
            runOnUiThread {
                busy = false
                if (isDestroyed) return@runOnUiThread
                filmBtn.text = "▶ World video"
                if (uri == null) toast("Could not make the video" + (problem?.let { ": $it" } ?: "")) else {
                    toast("World video saved")
                    items = list
                    show(list.indexOfFirst { it.uri == uri }.coerceAtLeast(0))
                }
            }
        }
    }

    private fun makeWorld() {
        val item = items.getOrNull(at) ?: return
        if (busy) return
        busy = true
        worldBtn.text = "Rolling up…"
        io.execute {
            var problem: String? = null
            val uri = try {
                PhotoSaver.planetFrom(applicationContext, item.uri)
            } catch (e: Throwable) {
                problem = e.message ?: "not enough memory"
                null
            }
            val list = MediaRepo.list(this)
            runOnUiThread {
                busy = false
                if (isDestroyed) return@runOnUiThread
                worldBtn.text = "◍ Make world"
                if (uri == null) toast("No world from this one: $problem") else {
                    items = list
                    show(list.indexOfFirst { it.uri == uri }.coerceAtLeast(0))
                }
            }
        }
    }

    private fun extract(item: MediaRepo.Item, clip: File): Boolean {
        val photo = File(cacheDir, "live_view.jpg")
        return try {
            contentResolver.openInputStream(item.uri)?.use { input -> photo.outputStream().use { input.copyTo(it) } }
            Motion.extract(photo, clip)
        } catch (e: IOException) {
            false
        } finally {
            photo.delete()
        }
    }

    /** Most chats and many galleries drop the moving part of a live photo; as an ordinary video it moves everywhere. */
    private fun shareClip(item: MediaRepo.Item) = io.execute {
        val clip = File(cacheDir, "live_share.mp4")
        val uri = try {
            if (extract(item, clip)) PhotoSaver.publishVideo(applicationContext, clip, item.name.removeSuffix(".MP.jpg").replace("IMG_", "LIVE_")) else null
        } catch (e: IOException) {
            null
        }
        clip.delete()
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            if (uri == null) toast("The moving part could not be saved") else {
                toast("Also saved in the gallery as a video")
                send(uri, "video/mp4")
            }
        }
    }

    /** Plays the moments around a live photo once, then shows the photo again. */
    private fun playLive() {
        val item = items.getOrNull(at) ?: return
        if (busy || !item.live || video.visibility == View.VISIBLE) return
        io.execute {
            val clip = File(cacheDir, "live_view.mp4")
            val ok = extract(item, clip)
            runOnUiThread {
                if (isDestroyed || items.getOrNull(at) != item || busy) return@runOnUiThread
                if (!ok) {
                    toast("This photo has no clip")
                    return@runOnUiThread
                }
                video.visibility = View.VISIBLE
                video.setVideoPath(clip.path)
                video.setOnPreparedListener {
                    image.visibility = View.GONE
                    video.start()
                }
                video.setOnCompletionListener {
                    video.stopPlayback()
                    video.visibility = View.GONE
                    image.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun loadPhoto(uri: Uri) {
        val bmp = read(uri)
        runOnUiThread {
            if (isDestroyed || items.getOrNull(at)?.uri != uri) return@runOnUiThread
            if (bmp == null) toast("This photo cannot be opened") else image.setImageBitmap(bmp)
            before = bmp
            // A live photo moves by itself once when it is opened.
            if (bmp != null && items.getOrNull(at)?.live == true) playLive()
        }
        // A photo taken with "also keep normal" has an untouched twin to compare with.
        val name = items.firstOrNull { it.uri == uri }?.name ?: return
        val twin = items.firstOrNull { it.name == name.removeSuffix(".jpg") + PhotoSaver.NORMAL + ".jpg" } ?: return
        val plain = read(twin.uri) ?: return
        runOnUiThread {
            if (isDestroyed || items.getOrNull(at)?.uri != uri || busy) return@runOnUiThread
            normal = plain
            compareNormal.visibility = View.VISIBLE
        }
    }

    private fun read(uri: Uri): Bitmap? =
        try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > 4096) d.setTargetSampleSize((longest + 4095) / 4096)
            }
        } catch (e: Exception) {
            null
        }

    private var busy = false

    private fun enhance() {
        val item = items.getOrNull(at) ?: return
        if (busy || item.video) return
        busy = true
        enhance.text = "Enhancing…"
        io.execute {
            val file = File(cacheDir, "enhance.jpg")
            var remark: String? = null
            val error = try {
                (contentResolver.openInputStream(item.uri) ?: throw IOException("Cannot open photo")).use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                val (done, note) = PhotoSaver.develop(
                    PhotoSaver.upright(PhotoSaver.decode(file), ExifInterface(file)), Recipe(enhance = true),
                )
                PhotoSaver.write(done, file)
                done.recycle()
                remark = note
                null
            } catch (e: Throwable) {
                e.message ?: "not enough memory"
            }
            val shown = if (error != null) null else ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, i, _ ->
                val longest = maxOf(i.size.width, i.size.height)
                if (longest > 4096) d.setTargetSampleSize((longest + 4095) / 4096)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                enhance.text = "✦ Enhance"
                if (shown == null) {
                    busy = false
                    toast("Could not enhance: $error")
                    return@runOnUiThread
                }
                after = shown
                enhanced = file
                image.setImageBitmap(shown)
                enhance.visibility = View.GONE
                focusBtn.visibility = View.GONE
                liveBtn.visibility = View.GONE
                turnBtn.visibility = View.GONE
                addBtn.visibility = View.GONE
                artBtn.visibility = View.GONE
                worldBtn.visibility = View.GONE
                filmBtn.visibility = View.GONE
                compareNormal.visibility = View.GONE
                browse.visibility = View.GONE
                review.visibility = View.VISIBLE
                remark?.let(::toast)
            }
        }
    }

    private fun saveEnhanced() {
        val file = enhanced ?: return
        io.execute {
            val uri = try {
                PhotoSaver.publish(applicationContext, file)
            } catch (e: IOException) {
                null
            }
            val list = MediaRepo.list(this)
            runOnUiThread {
                endReview()
                toast(if (uri == null) "Could not save the copy" else "Enhanced copy saved")
                if (uri != null) {
                    items = list
                    show(list.indexOfFirst { it.uri == uri }.coerceAtLeast(0))
                }
            }
        }
    }

    private fun endReview() {
        busy = false
        after = null
        enhanced = null
        image.setImageBitmap(before)
        enhance.visibility = View.VISIBLE
        focusBtn.visibility = View.VISIBLE
        if (items.getOrNull(at)?.live == true) liveBtn.visibility = View.VISIBLE
        turnBtn.visibility = View.VISIBLE
        addBtn.visibility = View.VISIBLE
        artBtn.visibility = View.VISIBLE
        if (items.getOrNull(at)?.name?.endsWith("_panorama.jpg") == true) worldBtn.visibility = View.VISIBLE
        items.getOrNull(at)?.let { if (!it.video && WorldVideo.has(this, it.name)) filmBtn.visibility = View.VISIBLE }
        if (normal != null) compareNormal.visibility = View.VISIBLE
        browse.visibility = View.VISIBLE
        review.visibility = View.GONE
    }

    private fun zoom() {
        scale = if (scale == 1f) 2.5f else 1f
        image.animate().scaleX(scale).scaleY(scale).setDuration(180).start()
    }

    private fun share() {
        val item = items.getOrNull(at) ?: return
        if (item.live) AlertDialog.Builder(this).setTitle("Share live photo as")
            .setItems(arrayOf("Moving video (works everywhere)", "Photo")) { _, i ->
                if (i == 0) shareClip(item) else send(item.uri, "image/jpeg")
            }.show()
        else send(item.uri, if (item.video) "video/mp4" else "image/jpeg")
    }

    private fun send(uri: Uri, type: String) {
        val send = Intent(Intent.ACTION_SEND).setType(type)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share"))
    }

    private fun confirmDelete() {
        val item = items.getOrNull(at) ?: return
        AlertDialog.Builder(this)
            .setTitle(if (item.video) "Delete video?" else "Delete photo?")
            .setMessage("${item.name}\nThis cannot be undone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ -> delete(item) }
            .show()
    }

    private fun delete(item: MediaRepo.Item) {
        try {
            contentResolver.delete(item.uri, null, null)
            removed()
        } catch (e: SecurityException) {
            // Shot by an earlier installation of the app: Android has to ask.
            if (Build.VERSION.SDK_INT >= 30) {
                val ask = MediaStore.createDeleteRequest(contentResolver, listOf(item.uri))
                systemDelete.launch(IntentSenderRequest.Builder(ask.intentSender).build())
            } else {
                toast("Android does not allow deleting this file here")
            }
        }
    }

    private fun removed() {
        items = items.filterIndexed { i, _ -> i != at }
        if (items.isEmpty()) finish() else show(at.coerceAtMost(items.size - 1))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }
}
