package io.github.sensengutierrez.lumacam

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.util.concurrent.Executors

@Suppress("UseSwitchCompatOrMaterialCode")
class SettingsActivity : ComponentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private lateinit var luts: LutStore
    private lateinit var folder: TextView
    private lateinit var updateStatus: TextView

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            changeFolder(uri)
        }
    }
    private var refresh: () -> Unit = {}

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private val pickLuts = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) importAll(uris)
    }

    private val pickProof = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) prove(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        luts = LutStore(this)
        val root = column().apply { fitsSystemWindows = true; setBackgroundColor(INK) }
        val top = row().apply { setPadding(dp(8), dp(4), dp(16), dp(4)) }
        top.addView(pill("Back") { finish() }, lp(WRAP, dp(44), margin = dp(3)))
        top.addView(label("Settings", 18f), lp(0, WRAP, 1f).apply { marginStart = dp(12) })
        root.addView(top, lp(MATCH, WRAP))
        val list = column().apply { setPadding(dp(20), dp(8), dp(20), dp(32)) }
        root.addView(ScrollView(this).apply { addView(list) }, lp(MATCH, 0, 1f))

        list.section("Luma Looks folder")
        folder = label("…", 15f)
        list.addView(folder)
        list.addView(label(
            "All your looks are kept here. Put your own .cube files in this folder and they show up in the camera.",
            13f, MUTED,
        ).apply { setPadding(0, dp(4), 0, dp(8)) })
        list.button("Choose another folder") { pickFolder.launch(null) }
        list.button("Use the default folder") { changeFolder(null) }
        list.button("Import .cube files") { pickLuts.launch(arrayOf("*/*")) }

        list.section("Camera")
        list.toggle("4K video", "Falls back to 1080p where the lens has no 4K", prefs.uhdVideo) { prefs.uhdVideo = it }
        list.toggle("Video stabilization", "Uses the motion sensor; Super steady is in the VIDEO mode", prefs.stabilize) { prefs.stabilize = it }
        list.toggle("Mirror selfies", "Save selfies the way you see them", prefs.mirrorSelfie) { prefs.mirrorSelfie = it }

        val voiceBtn = pill("") {}
        fun showVoice() { voiceBtn.text = "Voice guide: ${Voice.NAMES[prefs.voice]}" }
        showVoice()
        voiceBtn.setOnClickListener { prefs.voice = (prefs.voice + 1) % 3; showVoice() }
        list.addView(voiceBtn, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(8) })

        list.section("Watermark and ownership")
        val nameBtn = pill("") {}
        fun showName() { nameBtn.text = if (prefs.author.isEmpty()) "Your name: not set" else "Your name: ${prefs.author}" }
        showName()
        nameBtn.setOnClickListener {
            ask("Your name", "Shown in the watermark and written into every photo's details.", prefs.author) { prefs.author = it; showName() }
        }
        list.addView(nameBtn, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(8) })
        val markBtn = pill("") {}
        fun showMark() { markBtn.text = "Watermark design: " + WATERMARKS[prefs.watermark] }
        showMark()
        markBtn.setOnClickListener { startActivity(Intent(this, WatermarkActivity::class.java)) }
        refresh = { showName(); showMark() }
        list.addView(markBtn, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(8) })
        list.toggle("Hidden mark in photos", "Cannot be seen. Proves that a copy of a photo came from here", prefs.hiddenMark) { prefs.hiddenMark = it }
        val codeBtn = pill("") {}
        fun showCode() { codeBtn.text = if (prefs.passcode.isEmpty()) "Owner passcode: not set" else "Owner passcode: set" }
        showCode()
        codeBtn.setOnClickListener {
            ask(
                "Owner passcode",
                "Your photos get a hidden mark made from it, and only this passcode can find it again. Write it down: " +
                    "nobody can recover it, and photos taken with another passcode will not match.",
                prefs.passcode,
            ) { prefs.passcode = it; showCode() }
        }
        list.addView(codeBtn, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(8) })
        list.button("Check who made a photo or look") { pickProof.launch(arrayOf("*/*")) }

        if (prefs.lensReport.isNotEmpty()) {
            list.section("Lenses this phone offers")
            list.addView(label(prefs.lensReport, 13f, MUTED))
            list.button("Share lens info") {
                val text = "${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}, " +
                    "LumaCam ${BuildConfig.VERSION_NAME}\n${prefs.lensReport}"
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share"))
            }
        }

        list.section("Updates")
        list.addView(label("LumaCam ${BuildConfig.VERSION_NAME}", 15f))
        list.addView(label(
            (if (BuildConfig.DEBUG) "Test build" else if (Origin.genuine(this)) "✔ Original, signed by ${Origin.MAKER}" else "Not an original release") +
                "\n© 2026 ${Origin.MAKER}. All rights reserved.", 13f, MUTED,
        ))
        updateStatus = label("", 13f, MUTED)
        list.addView(updateStatus)
        list.toggle("Check on startup", null, prefs.autoUpdateCheck) { prefs.autoUpdateCheck = it }
        list.button("Check for updates now") { checkNow() }
        list.button("All versions on GitHub") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Updater.SITE)))
        }
        setContentView(root)
        refreshFolder()
        // The emulator test cannot use the file picker.
        if (BuildConfig.DEBUG) intent.getStringExtra("prove")?.let { prove(Uri.parse(it)) }
    }

    private fun ask(title: String, hint: String, now: String, done: (String) -> Unit) {
        val input = android.widget.EditText(this).apply {
            setText(now)
            isSingleLine = true
            filters = arrayOf(android.text.InputFilter.LengthFilter(40))
        }
        val box = column().apply {
            setPadding(dp(24), dp(4), dp(24), 0)
            addView(input, lp(MATCH, WRAP))
        }
        AlertDialog.Builder(this).setTitle(title).setMessage(hint).setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ -> done(input.text.toString()) }.show()
    }

    /** Looks for our hidden marks in a photo or in a .cube file. */
    private fun prove(uri: Uri) {
        toast("Checking…")
        io.execute {
            val text = try {
                val head = contentResolver.openInputStream(uri)?.use { s -> ByteArray(4).also { s.read(it) } } ?: ByteArray(4)
                val picture = head[0] == 0xFF.toByte() || (head[1] == 'P'.code.toByte() && head[2] == 'N'.code.toByte()) || head[0] == 'R'.code.toByte()
                if (picture) provePhoto(uri) else proveLook(uri)
            } catch (e: Throwable) {
                "This file cannot be checked: ${e.message}"
            }
            runOnUiThread {
                if (!isDestroyed) AlertDialog.Builder(this).setTitle("Who made this?").setMessage(text).setPositiveButton("OK", null).show()
            }
        }
    }

    private fun provePhoto(uri: Uri): String {
        val b = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(contentResolver, uri)) { d, i, _ ->
            d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            val k = 1600f / maxOf(i.size.width, i.size.height)
            if (k < 1) d.setTargetSize((i.size.width * k).toInt(), (i.size.height * k).toInt())
        }
        val pix = ArrayPix(b.width, b.height)
        BitmapPix(b).read(0, b.height, pix.px)
        val code = prefs.passcode
        val app = Mark.find(pix, Mark.APP) >= Mark.SURE
        val mine = code.isNotEmpty() && Mark.find(pix, Stamp.mine(code)) >= Mark.SURE
        val author = try {
            contentResolver.openInputStream(uri)?.use { androidx.exifinterface.media.ExifInterface(it).getAttribute("Artist") }
        } catch (e: Exception) {
            null
        }
        return listOfNotNull(
            if (mine) "✔ This is YOUR photo. It carries your passcode."
            else if (code.isEmpty()) "Set your owner passcode to check for your own mark."
            else "Your passcode was not found in it.",
            if (app) "✔ Taken with LumaCam." else "No LumaCam mark found. It may be from another app, heavily edited, or cropped.",
            author?.let { "Author written in the file: $it" },
        ).joinToString("\n\n")
    }

    private fun proveLook(uri: Uri): String {
        if (prefs.passcode.isEmpty()) return "Set your owner passcode first, then check the look again."
        val fits = contentResolver.openInputStream(uri)!!.bufferedReader().useLines { Mark.cube(it, prefs.passcode) }
        val percent = (fits * 100).toInt()
        return if (fits > 0.9f) "✔ This look is YOURS. $percent% of its numbers carry your passcode."
        else "This look does not carry your passcode ($percent% fits; chance alone gives about 50%)."
    }

    private fun LinearLayout.section(name: String) {
        addView(label(name, 13f, AMBER).apply { setPadding(0, dp(24), 0, dp(6)) })
    }

    private fun LinearLayout.button(text: String, onClick: () -> Unit) {
        addView(pill(text, onClick), LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(8) })
    }

    private fun LinearLayout.toggle(name: String, hint: String?, value: Boolean, onChange: (Boolean) -> Unit) {
        addView(Switch(context).apply {
            text = if (hint == null) name else "$name\n$hint"
            textSize = 15f
            setTextColor(PAPER)
            isChecked = value
            minHeight = dp(52)
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private fun refreshFolder() = io.execute {
        val where = luts.folderLabel()
        val mine = luts.list().count { !it.bundled }
        runOnUiThread { folder.text = "$where\nYour looks: $mine" }
    }

    private fun changeFolder(uri: Uri?) = io.execute {
        val text = try {
            val moved = luts.changeFolder(uri)
            if (moved > 0) "Folder changed, $moved look(s) brought along" else "Looks folder changed"
        } catch (e: Exception) {
            "Folder not changed: ${e.message}"
        }
        runOnUiThread { toast(text) }
        refreshFolder()
    }

    private fun importAll(uris: List<Uri>) = io.execute {
        var ok = 0
        val failed = ArrayList<String>()
        for (u in uris) try {
            luts.import(u)
            ok++
        } catch (e: Exception) {
            failed += "${u.lastPathSegment?.substringAfterLast('/')}: ${e.message}"
        }
        runOnUiThread {
            if (failed.isEmpty()) toast("$ok look(s) added")
            else AlertDialog.Builder(this).setTitle("$ok added, ${failed.size} not added")
                .setMessage(failed.joinToString("\n")).setPositiveButton("OK", null).show()
        }
        refreshFolder()
    }

    private fun checkNow() {
        updateStatus.text = "Checking…"
        io.execute {
            try {
                val release = Updater.check()
                runOnUiThread {
                    if (release == null) updateStatus.text = "You have the latest version"
                    else {
                        updateStatus.text = "Version ${release.version} is available"
                        UpdateFlow.start(this, io, release)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { updateStatus.text = "Could not check: ${e.message}" }
            }
        }
    }

    companion object {
        val WATERMARKS = listOf("Off", "Name", "Date and time", "Name, date and time")
    }

    private fun toast(s: String) = Toast.makeText(applicationContext, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }
}
