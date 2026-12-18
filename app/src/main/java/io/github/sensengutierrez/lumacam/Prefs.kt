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
    /** 0 auto (on for the Film looks), 1 off, 2 light, 3 strong. */
    var filmTexture: Int
        get() = p.getInt("film_texture", 0)
        set(v) = p.edit { putInt("film_texture", v) }
    var lutFolder: String?
        get() = p.getString("lut_folder", null)
        set(v) = p.edit { putString("lut_folder", v) }
    var uhdVideo: Boolean
        get() = p.getBoolean("uhd_video", false)
        set(v) = p.edit { putBoolean("uhd_video", v) }
    /** Video: 0 as held, 1 steady, 2 super steady (cuts more off the edges). */
    var steady: Int
        get() = p.getInt("steady", 1)
        set(v) = p.edit { putInt("steady", v) }
    var stabilize: Boolean
        get() = steady > 0
        set(v) { steady = if (v) maxOf(1, steady) else 0 }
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
    /** How portraits and cinematic video decide what stays sharp: 0 AI, 1 focus spot, 2 no added blur. */
    var blurMode: Int
        get() = p.getInt("blur_mode", 0)
        set(v) = p.edit { putInt("blur_mode", v) }
    var focusSize: Int
        get() = p.getInt("focus_size", 40)
        set(v) = p.edit { putInt("focus_size", v) }
    var phoneStyle: Boolean
        get() = p.getBoolean("phone_style", false)
        set(v) = p.edit { putBoolean("phone_style", v) }
    var clarity: Int
        get() = p.getInt("clarity", 50)
        set(v) = p.edit { putInt("clarity", v) }
    var keepNormal: Boolean
        get() = p.getBoolean("keep_normal", true)
        set(v) = p.edit { putBoolean("keep_normal", v) }
    var lapseSpeed: Int
        get() = p.getInt("lapse_speed", 10)
        set(v) = p.edit { putInt("lapse_speed", v) }
    var slowFps: Int
        get() = p.getInt("slow_fps", 120)
        set(v) = p.edit { putInt("slow_fps", v) }
    /** Strength of the fisheye bulge, 0..100. */
    var curve: Int
        get() = p.getInt("fx_curve", 60)
        set(v) = p.edit { putInt("fx_curve", v) }
    /** Picture shapes: 0 full screen, 1 4:3, 2 16:9, 3 square. */
    var photoShape: Int
        get() = p.getInt("photo_shape", 1)
        set(v) = p.edit { putInt("photo_shape", v) }
    var videoShape: Int
        get() = p.getInt("video_shape", 2)
        set(v) = p.edit { putInt("video_shape", v) }
    /** Camera number used for close-ups; empty is the main lens. */
    var macroLens: String
        get() = p.getString("macro_lens", "") ?: ""
        set(v) = p.edit { putString("macro_lens", v) }
    /** Learned colour gains of the hidden ultrawide, as "red,green,blue". */
    var lensGain: FloatArray?
        get() = p.getString("lens_gain", null)?.split(",")?.mapNotNull(String::toFloatOrNull)?.takeIf { it.size == 3 }?.toFloatArray()
        set(v) = p.edit { putString("lens_gain", v?.joinToString(",")) }
    /** Product photos: number of the backdrop in [Studio.BACKDROPS], and whether whites are made white. */
    var backdrop: Int
        get() = p.getInt("backdrop", 0).coerceIn(0, Studio.BACKDROPS.size - 1)
        set(v) = p.edit { putInt("backdrop", v) }
    var trueWhite: Boolean
        get() = p.getBoolean("true_white", true)
        set(v) = p.edit { putBoolean("true_white", v) }
    /** Photos: take out a slant and put the lines straight, as a part of Smart AI. */
    var straighten: Boolean
        get() = p.getBoolean("straighten", true)
        set(v) = p.edit { putBoolean("straighten", v) }
    /** What to go back to when Smart AI is switched off. */
    var styleBefore: Boolean
        get() = p.getBoolean("style_before", false)
        set(v) = p.edit { putBoolean("style_before", v) }
    var live: Boolean
        get() = p.getBoolean("live", false)
        set(v) = p.edit { putBoolean("live", v) }
    var touchShoot: Boolean
        get() = p.getBoolean("touch_shoot", false)
        set(v) = p.edit { putBoolean("touch_shoot", v) }
    var level: Boolean
        get() = p.getBoolean("level", true)
        set(v) = p.edit { putBoolean("level", v) }
    /** Visible watermark: 0 none, 1 name, 2 time, 3 both. */
    var watermark: Int
        get() = p.getInt("watermark", 0)
        set(v) = p.edit { putInt("watermark", v) }
    var author: String
        get() = p.getString("author", "") ?: ""
        set(v) = p.edit { putString("author", v.trim()) }
    var passcode: String
        get() = p.getString("passcode", "") ?: ""
        set(v) = p.edit { putString("passcode", v.trim()) }
    var hiddenMark: Boolean
        get() = p.getBoolean("hidden_mark", true)
        set(v) = p.edit { putBoolean("hidden_mark", v) }
    /** Spoken guides: 0 off, 1 English, 2 Tagalog. */
    var voice: Int
        get() = p.getInt("voice", 1).coerceIn(0, 2)
        set(v) = p.edit { putInt("voice", v) }
    /** WORLD begins with a selfie and puts the person into it at the end. */
    var selfieFirst: Boolean
        get() = p.getBoolean("selfie_first", true)
        set(v) = p.edit { putBoolean("selfie_first", v) }
    /** The design of the visible watermark, as numbers into the lists of [Stamp]. */
    var markLook: Stamp.Look
        get() = Stamp.Look.parse(p.getString("mark_look", null))
        set(v) = p.edit { putString("mark_look", v.toString()) }
    /** How "Add me" photos are taken: 0 the phone stands, 1 on a stick, 2 from one hand, tilted from face to feet. */
    var meWay: Int
        get() = p.getInt("me_way", 2).coerceIn(0, 2)
        set(v) = p.edit { putInt("me_way", v) }
    var lensReport: String
        get() = p.getString("lens_report", null) ?: ""
        set(v) = p.edit { putString("lens_report", v) }
    var autoUpdateCheck: Boolean
        get() = p.getBoolean("auto_update", true)
        set(v) = p.edit { putBoolean("auto_update", v) }
}
