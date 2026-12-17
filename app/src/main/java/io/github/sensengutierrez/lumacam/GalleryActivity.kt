package io.github.sensengutierrez.lumacam

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import java.util.concurrent.Executors

class GalleryActivity : ComponentActivity() {
    private val io = Executors.newFixedThreadPool(3)
    private var items = emptyList<MediaRepo.Item>()
    private val cache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private lateinit var grid: GridView
    private lateinit var title: TextView
    private lateinit var empty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column().apply { fitsSystemWindows = true; setBackgroundColor(INK) }
        val top = row().apply { setPadding(dp(8), dp(4), dp(16), dp(8)) }
        title = label("Gallery", 18f)
        top.addView(pill("Back") { finish() }, lp(WRAP, dp(44), margin = dp(3)))
        top.addView(title, lp(0, WRAP, 1f).apply { marginStart = dp(12) })
        root.addView(top, lp(MATCH, WRAP))
        val body = FrameLayout(this)
        grid = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(2)
            verticalSpacing = dp(2)
            adapter = Adapter()
            setOnItemClickListener { _, _, at, _ ->
                startActivity(
                    Intent(this@GalleryActivity, ViewerActivity::class.java).putExtra("uri", items[at].uri.toString()),
                )
            }
        }
        empty = label("No photos or videos yet.\nWhat you shoot with LumaCam shows up here.", 15f, MUTED).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        body.addView(grid, FrameLayout.LayoutParams(MATCH, MATCH))
        body.addView(empty, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(body, lp(MATCH, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        io.execute {
            val list = MediaRepo.list(this)
            runOnUiThread {
                items = list
                title.text = if (list.isEmpty()) "Gallery" else "Gallery (${list.size})"
                empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                (grid.adapter as Adapter).notifyDataSetChanged()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private inner class Square : FrameLayout(this@GalleryActivity) {
        val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val badge = context.label("▶ Video", 12f).apply {
            setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
            background = context.glass(10)
        }

        init {
            addView(image, LayoutParams(MATCH, MATCH))
            addView(badge, LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(context.dp(6), 0, 0, context.dp(6))
            })
            setBackgroundColor(0xFF1C2128.toInt())
        }

        override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, w)
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(at: Int) = items[at]
        override fun getItemId(at: Int) = at.toLong()

        override fun getView(at: Int, old: View?, parent: ViewGroup): View {
            val cell = old as? Square ?: Square()
            val item = items[at]
            val key = "${item.uri} ${item.added}"
            cell.tag = key
            cell.contentDescription = item.name
            cell.badge.text = if (item.video) "▶ Video" else "◉ Live"
            cell.badge.visibility = if (item.video || item.live) View.VISIBLE else View.GONE
            val hit = cache.get(key)
            cell.image.setImageBitmap(hit)
            if (hit == null && !io.isShutdown) io.execute {
                val bmp = try {
                    contentResolver.loadThumbnail(item.uri, Size(360, 360), null)
                } catch (e: Exception) {
                    null
                } ?: return@execute
                cache.put(key, bmp)
                runOnUiThread { if (cell.tag == key) cell.image.setImageBitmap(bmp) }
            }
            return cell
        }
    }
}
