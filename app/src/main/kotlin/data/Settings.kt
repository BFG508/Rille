package app.rille.dj.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.edit
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Preferences that Compose can observe: reading one in a composable subscribes to it. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun <T> pref(initial: T, save: SharedPreferences.Editor.(T) -> Unit) = object : ReadWriteProperty<Any?, T> {
        private val state = mutableStateOf(initial)
        override fun getValue(thisRef: Any?, property: KProperty<*>): T = state.value
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
            if (value == state.value) return
            state.value = value
            prefs.edit { save(value) }
        }
    }

    private fun flag(key: String, default: Boolean) = pref(prefs.getBoolean(key, default)) { putBoolean(key, it) }
    private fun number(key: String, default: Int) = pref(prefs.getInt(key, default)) { putInt(key, it) }
    private fun real(key: String, default: Float) = pref(prefs.getFloat(key, default)) { putFloat(key, it) }
    private fun text(key: String, default: String) = pref(prefs.getString(key, default) ?: default) { putString(key, it) }

    // Decks
    var tempoRange by number("tempoRange", 8)
    var keylock by flag("keylock", true)
    var quantize by flag("quantize", true)
    /** Sync lines up whole bars, not just beats. */
    var syncBars by flag("syncBars", true)
    var autoSync by flag("autoSync", true)
    var resetTempo by flag("resetTempo", true)
    var startAtFirstBeat by flag("startAtFirstBeat", true)
    var autoGain by flag("autoGain", true)
    var brakeSec by real("brakeSec", 0f)
    var startSec by real("startSec", 0f)
    var platterBends by flag("platterBends", false)
    var fourDecks by flag("fourDecks", false)

    // Mixer
    var curve by number("curve", 0)
    var reverseCrossfader by flag("reverseCrossfader", false)
    var resonance by real("resonance", 0.4f)
    var micDuck by real("micDuck", 0.5f)

    // Piano
    var pianoSound by number("pianoSound", 0)
    var pianoOctave by number("pianoOctave", 4)
    var pianoInKey by flag("pianoInKey", false)

    // Library
    var keyNotation by number("keyNotation", 0)
    var bpmRange by number("bpmRange", 0)
    var autoAnalyse by flag("autoAnalyse", true)
    var sort by number("sort", 0)
    var sortDescending by flag("sortDescending", false)
    var folders by text("folders", "")
    var minSeconds by number("minSeconds", 30)

    // Screen
    var waveZoom by real("waveZoom", 1f)
    var haptics by flag("haptics", true)
    var keepAwake by flag("keepAwake", true)
    var remaining by flag("remaining", true)
    var orientation by number("orientation", 0)

    // Audio
    var bursts by number("bursts", 2)
    var phonesMode by number("phonesMode", 0)
    var phonesGain by real("phonesGain", 0.9f)
    var phonesMix by real("phonesMix", 0f)
    var shareAudio by flag("shareAudio", false)
    var pauseOnUnplug by flag("pauseOnUnplug", true)
    var recordFormat by number("recordFormat", 1)

    // Automix
    var mixStyle by number("mixStyle", 0)
    var mixBeats by number("mixBeats", 32)
    /** Row ids of the queue, in order. */
    var queue by text("queue", "")

    /** Track on each deck, to find the console as it was left. */
    var lastDecks by text("lastDecks", "")
    var midiMap by text("midiMap", "")
    var welcomed by flag("welcomed", false)
    var seeded by number("seeded", 0)

    /** Limits handed to the tempo detector; (0, 0) lets it decide. */
    fun bpmLimits(): Pair<Float, Float> = BPM_RANGES[bpmRange.coerceIn(BPM_RANGES.indices)]

    companion object {
        val BPM_RANGES = listOf(0f to 0f, 60f to 120f, 70f to 140f, 80f to 160f, 90f to 180f, 100f to 200f)
        val TEMPO_RANGES = listOf(6, 8, 10, 16, 25, 50)
    }
}
