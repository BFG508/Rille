package app.rille.dj.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.data.Key

/** The digital piano. Sounds follow PianoSound in Piano.h. */
class Piano(private val console: Console) {
    private val settings get() = console.settings

    /** Notes sounding under a finger or a MIDI key. */
    val held = mutableStateListOf<Int>()
    var sustain by mutableStateOf(false)
        private set
    /** On screen, so that a MIDI keyboard knows where to play. */
    var open = false

    /** The key of what is playing, or -1. */
    val key: Int
        get() = leader?.soundingKey ?: -1

    /** The deck whose key guides the piano: the one that leads, or any that is playing or loaded. */
    val leader: Deck?
        get() = console.decks.firstOrNull { it.leader && it.soundingKey >= 0 }
            ?: console.decks.firstOrNull { it.playing && it.soundingKey >= 0 }
            ?: console.decks.firstOrNull { it.loaded && it.soundingKey >= 0 }

    fun restore() {
        choose(settings.pianoSound)
        pedal(false)
    }

    fun choose(sound: Int) {
        settings.pianoSound = sound.mod(SOUNDS)
        Native.mixParam(MixParam.PIANO_SOUND, settings.pianoSound.toFloat())
    }

    fun octave(o: Int) {
        settings.pianoOctave = o.coerceIn(1, 7)
    }

    fun pedal(on: Boolean) {
        sustain = on
        Native.mixParam(MixParam.PIANO_SUSTAIN, if (on) 1f else 0f)
    }

    fun down(note: Int, velocity: Float) {
        if (note !in LOW..HIGH) return
        console.aboutToPlay()
        if (note !in held) held += note
        Native.command(Op.KEY_DOWN, note, velocity.toDouble(), 0.0, 0)
    }

    fun up(note: Int) {
        if (held.remove(note)) Native.command(Op.KEY_UP, note, 0.0, 0.0, 0)
    }

    fun stop() {
        held.clear()
        Native.command(Op.KEYS_STOP, 0, 0.0, 0.0, 0)
    }

    /** With the guide on, a key outside the scale plays its neighbour below (or above for A0), so nothing can clash with the track. */
    fun inKey(note: Int): Int {
        if (!settings.pianoInKey || Key.has(key, note)) return note
        return if (note > LOW) note - 1 else (note + 1).coerceAtMost(HIGH)
    }

    companion object {
        const val SOUNDS = 4
        const val LOW = 21
        const val HIGH = 108
    }
}
