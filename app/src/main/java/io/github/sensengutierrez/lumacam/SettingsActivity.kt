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
    private val pickLuts = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) importAll(uris)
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
        updateStatus = label("", 13f, MUTED)
        list.addView(updateStatus)
        list.toggle("Check on startup", null, prefs.autoUpdateCheck) { prefs.autoUpdateCheck = it }
        list.button("Check for updates now") { checkNow() }
        list.button("All versions on GitHub") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Updater.SITE)))
        }
        setContentView(root)
        refreshFolder()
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

    private fun toast(s: String) = Toast.makeText(applicationContext, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }
}
