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
    var autoUpdateCheck: Boolean
        get() = p.getBoolean("auto_update", true)
        set(v) = p.edit { putBoolean("auto_update", v) }
}
