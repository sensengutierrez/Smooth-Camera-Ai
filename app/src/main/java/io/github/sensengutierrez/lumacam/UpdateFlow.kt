package io.github.sensengutierrez.lumacam

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import java.util.concurrent.ExecutorService

/** The "one tap" part of updating: ask, download, hand over to Android. */
object UpdateFlow {
    private var running = false

    fun start(activity: Activity, worker: ExecutorService, release: Updater.Release) {
        if (running) return
        if (!activity.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity)
                .setTitle("Allow updates")
                .setMessage("Android needs your permission for LumaCam to install its own updates. Turn it on, then tap Update again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open settings") { _, _ ->
                    activity.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.fromParts("package", activity.packageName, null),
                        ),
                    )
                }.show()
            return
        }
        running = true
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Updating to ${release.version}")
            .setMessage("Downloading… 0%")
            .setPositiveButton("Hide", null).show()
        val app = activity.applicationContext
        worker.execute {
            var error: String? = null
            try {
                val apk = Updater.download(app, release) { pct ->
                    activity.runOnUiThread { if (dialog.isShowing) dialog.setMessage("Downloading… $pct%") }
                }
                Updater.install(app, apk)
                apk.delete()
            } catch (e: Exception) {
                error = e.message ?: "unknown error"
            }
            activity.runOnUiThread {
                running = false
                if (dialog.isShowing && !activity.isDestroyed) dialog.dismiss()
                if (error != null) Toast.makeText(app, "Update failed: $error", Toast.LENGTH_LONG).show()
            }
        }
    }
}
