package io.github.sensengutierrez.lumacam

import android.content.Context
import androidx.core.content.edit

/** Everything the app remembers between launches. */
class Prefs(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("lumacam", Context.MODE_PRIVATE)

    var grid: Boolean
        get() = p.getBoolean("grid", true)
        set(v) = p.edit { putBoolean("grid", v) }
    var timer: Int
        get() = p.getInt("timer", 0)
        set(v) = p.edit { putInt("timer", v) }
    var flash: Int
        get() = p.getInt("flash", 0)
        set(v) = p.edit { putInt("flash", v) }
    var lutId: String?
        get() = p.getString("lut_id", null)
        set(v) = p.edit { putString("lut_id", v) }
    var lutStrength: Int
        get() = p.getInt("lut_strength", 100)
        set(v) = p.edit { putInt("lut_strength", v) }
    var lutFolder: String?
        get() = p.getString("lut_folder", null)
        set(v) = p.edit { putString("lut_folder", v) }
    var uhdVideo: Boolean
        get() = p.getBoolean("uhd_video", false)
        set(v) = p.edit { putBoolean("uhd_video", v) }
    var stabilize: Boolean
        get() = p.getBoolean("stabilize", true)
        set(v) = p.edit { putBoolean("stabilize", v) }
    var mirrorSelfie: Boolean
        get() = p.getBoolean("mirror_selfie", false)
        set(v) = p.edit { putBoolean("mirror_selfie", v) }
    var hdr: Boolean
        get() = p.getBoolean("hdr", false)
        set(v) = p.edit { putBoolean("hdr", v) }
    var aiEnhance: Boolean
        get() = p.getBoolean("ai_enhance", false)
        set(v) = p.edit { putBoolean("ai_enhance", v) }
    var portraitBlur: Int
        get() = p.getInt("portrait_blur", 55)
        set(v) = p.edit { putInt("portrait_blur", v) }
    var zoomOut: Int
        get() = p.getInt("fx_zoom_out", 100)
        set(v) = p.edit { putInt("fx_zoom_out", v) }
    var spin: Boolean
        get() = p.getBoolean("fx_spin", false)
        set(v) = p.edit { putBoolean("fx_spin", v) }
    var lensReport: String
        get() = p.getString("lens_report", null) ?: ""
        set(v) = p.edit { putString("lens_report", v) }
    var autoUpdateCheck: Boolean
        get() = p.getBoolean("auto_update", true)
        set(v) = p.edit { putBoolean("auto_update", v) }
}
