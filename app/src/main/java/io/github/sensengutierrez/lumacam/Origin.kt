package io.github.sensengutierrez.lumacam

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.security.MessageDigest

/** Tells the real LumaCam from a repackaged one: only the maker holds the key that signs every release. */
object Origin {
    const val MAKER = "sensengutierrez"
    private const val KEY = "5b9bc20b3e924faaebb2a62bb603d3676cfa3e6a0d58e428530b140469b027ba"

    fun genuine(context: Context): Boolean = try {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        info.signingInfo?.apkContentsSigners.orEmpty().any { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } == KEY
        }
    } catch (e: Exception) {
        Log.w("LumaCam", "origin", e)
        true // never blame a real copy for a phone's hiccup
    }
}
