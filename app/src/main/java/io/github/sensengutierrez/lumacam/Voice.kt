package io.github.sensengutierrez.lumacam

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/** Reads the guides aloud, for when nobody can look at the screen. Uses the phone's own voice. Main thread only. */
class Voice(context: Context, private val prefs: Prefs) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var speech: TextToSpeech? = null
    private var ready = false
    private var closed = false

    /** The language that the phone can really speak. */
    private var tagalog = false
    private var waiting: String? = null

    private var shown = ""
    private var since = 0L
    private val said = HashMap<String, Long>()

    /** Tells once when the phone has no voice for what was chosen. */
    var onProblem: ((String) -> Unit)? = null

    val silent get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0

    /** Gets the phone's voice going, which takes a moment. */
    fun warm() {
        if (closed || speech != null || prefs.voice == 0) return
        speech = TextToSpeech(app) { status ->
            main.post {
                if (closed) return@post
                if (status != TextToSpeech.SUCCESS) {
                    Log.i("LumaCam", "voice: none on this phone")
                    onProblem?.invoke("This phone has no voice. Install \"Speech Services by Google\" from the Play Store.")
                    return@post
                }
                ready = true
                choose()
                waiting?.let { tell(it) }
                waiting = null
            }
        }
    }

    /** Call after the language was changed. */
    fun choose() {
        said.clear()
        if (prefs.voice == 0) speech?.stop()
        if (speech == null) return warm()
        val s = speech ?: return
        if (!ready || prefs.voice == 0) return
        fun can(l: Locale) = try {
            s.setLanguage(l) >= TextToSpeech.LANG_AVAILABLE
        } catch (e: RuntimeException) {
            false
        }
        tagalog = prefs.voice == 2 && (can(Locale("fil", "PH")) || can(Locale("tl", "PH")))
        if (!tagalog) {
            if (!can(Locale.US)) can(Locale.getDefault())
            if (prefs.voice == 2) onProblem?.invoke("No Tagalog voice on this phone yet, so it speaks English")
        }
        s.setSpeechRate(1.05f)
        Log.i("LumaCam", "voice: ${if (tagalog) "Tagalog" else "English"}")
    }

    /**
     * The status that the guide shows right now; call it as often as you like. It is read once it has stayed for a
     * moment, and again after [again] milliseconds if it is still the same.
     */
    fun status(text: String, again: Long) {
        if (prefs.voice == 0) return
        val now = SystemClock.elapsedRealtime()
        if (text != shown) {
            shown = text
            since = now
        }
        if (now - since < 450) return
        val last = said[text]
        if (last != null && now - last < again) return
        // Let the last sentence end, unless this one has just become true and the other is old news.
        // What is merely good to know always waits.
        if (speech?.isSpeaking == true && (now - since < 1500 || again >= 20_000)) return
        said[text] = now
        speak(text, true)
    }

    /** Says [text] now. */
    fun tell(text: String) {
        said[text] = SystemClock.elapsedRealtime()
        speak(text, true)
    }

    /** Says [text] after what is being said. */
    fun then(text: String) = speak(text, false)

    private fun speak(text: String, now: Boolean) {
        if (closed || prefs.voice == 0) return
        if (!ready) {
            waiting = text
            warm()
            return
        }
        val words = if (tagalog) TAGALOG[text] ?: text else text
        val plain = words.replace('·', ',').replace("…", "")
        speech?.speak(plain, if (now) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "guide")
        if (BuildConfig.DEBUG) Log.i("LumaCam", "voice says: $plain")
    }

    /** Shows the volume slider; the volume keys are the shutter. From silence it starts at a third. */
    fun showVolume() {
        val all = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        try {
            if (silent) audio.setStreamVolume(AudioManager.STREAM_MUSIC, (all + 2) / 3, AudioManager.FLAG_SHOW_UI)
            else audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
        } catch (e: SecurityException) {
            Log.i("LumaCam", "volume: ${e.message}")
        }
    }

    fun hush() {
        waiting = null
        shown = ""
        said.clear()
        speech?.stop()
    }

    fun close() {
        closed = true
        speech?.shutdown()
        speech = null
    }

    companion object {
        val NAMES = listOf("Off", "English", "Tagalog")

        private val TAGALOG = mapOf(
            "Raise the phone" to "Itaas mo ang phone",
            "Lower the phone" to "Ibaba mo ang phone",
            "Tilt the phone down a little" to "Iyuko mo nang kaunti ang phone",
            "Hold the phone upright, not sideways" to "Itayo mo ang phone, huwag pahiga",
            "Hold the phone straight" to "Ituwid mo ang phone",
            "Good! Press the button" to "Ayos! Pindutin mo ang button",
            "Now point straight up" to "Ngayon, itutok mo diretso sa taas",
            "Now point straight down" to "Ngayon, itutok mo diretso sa baba",
            "Done!" to "Tapos na!",
            "Hold still…" to "Huwag gagalaw",
            "Stay in line" to "Diretso lang",
            "Slower, slower…" to "Dahan dahan lang",
            "Keep turning · press to finish" to "Tuloy lang sa pag ikot. Pindutin kapag tapos na",
            "Missed a spot, go back" to "May nalaktawan, bumalik ka nang kaunti",
            "Go on to the gap in the ring" to "Tuloy ka lang, may kulang pa",
            "Almost there!" to "Malapit na!",
            "Turn slowly to the right" to "Umikot ka nang dahan dahan, pakanan",
            "Turn slowly to the left" to "Umikot ka nang dahan dahan, pakaliwa",
            "Walk slowly around the phone. Keep the phone in one place." to "Maglakad ka nang dahan dahan paikot sa phone. Panatilihin ang phone sa iisang puwesto.",
            "Turn slowly, then press again to finish." to "Dahan dahan lang sa pag ikot, tapos pindutin ulit kapag tapos na.",
            "Halfway there. Keep going." to "Kalahati na. Tuloy lang.",
            "Building your world." to "Binubuo na ang mundo mo.",
            "Your world is ready. Open it and tap Add me." to "Tapos na ang mundo mo. Buksan mo, at pindutin ang Add me.",
            "Joining the panorama." to "Pinagdudugtong na ang panorama.",
            "Panorama saved" to "Na save na ang panorama",
            "Turn further around to make a world" to "Kulang ang ikot. Ulitin mo, at umikot nang buo",
            "Step into the picture" to "Pumasok ka sa larawan",
            "Step back until your feet show" to "Umatras ka hanggang makita ang paa mo",
            "Step back a little" to "Umatras ka nang kaunti",
            "Come a little closer" to "Lumapit ka nang kaunti",
            "Move to the middle" to "Pumunta ka sa gitna",
            "Good! Stay there" to "Ayos! Diyan ka lang",
            "Hold the phone up high, look down at it, and press the button." to "Itaas mo ang phone, tumingin ka rito, tapos pindutin ang button.",
            "Now tilt the phone down slowly, to your feet" to "Ngayon, dahan dahan mong itutok pababa, hanggang sa paa",
            "A little further down" to "Kaunti pang baba",
            "Too little was seen. Tilt further down next time." to "Kulang ang nakuha. Ulitin, at itutok pa sa baba.",
            "Got it! Putting you together." to "Ayos! Binubuo ka na.",
            "Look at the camera" to "Tumingin ka sa camera",
            "Put the phone down, press the button, then step back." to "Ipatong mo ang phone, pindutin ang button, tapos umatras ka.",
            "Hold the stick out and press the button." to "Iunat mo ang stick at pindutin ang button.",
            "Nobody found. Try again with more light." to "Walang nakita. Ulitin mo sa mas maliwanag.",
            "First a photo of you." to "Ikaw muna ang kukunan.",
            "Now the world. Hold the phone upright." to "Ngayon naman ang mundo. Itayo mo ang phone.",
            "Good! Starting…" to "Ayos! Magsisimula na",
            "Done! This is you in your world." to "Tapos na! Ito ka sa mundo mo.",
            "Keep turning" to "Tuloy lang sa pag ikot",
            "Got it!" to "Ayos, nakuha na!",
            "3" to "Tatlo", "2" to "Dalawa", "1" to "Isa",
        )
    }
}
