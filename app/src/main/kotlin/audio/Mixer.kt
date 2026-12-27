package app.rille.dj.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.data.Settings

/** Crossfader, levels, headphones and microphone, as the screen shows them and the engine hears them. */
class Mixer(private val settings: Settings) {
    var crossfader by mutableFloatStateOf(0f)
        private set
    var master by mutableFloatStateOf(0.8f)
        private set
    /** Deck forced to lead, or -1. */
    var pinned by mutableIntStateOf(-1)
        private set
    var phonesMix by mutableFloatStateOf(settings.phonesMix)
        private set
    var phonesGain by mutableFloatStateOf(settings.phonesGain)
        private set
    var micGain by mutableFloatStateOf(0.7f)
        private set
    var samplerGain by mutableFloatStateOf(0.8f)
        private set
    var pianoGain by mutableFloatStateOf(0.8f)
        private set

    fun restore() {
        moveMaster(master)
        moveCrossfader(0f)
        curve(settings.curve)
        Native.mixParam(MixParam.PHONES_MODE, settings.phonesMode.toFloat())
        turnPhones(phonesGain)
        turnPhonesMix(phonesMix)
        turnMic(micGain)
        turnSampler(samplerGain)
        turnPiano(pianoGain)
        Native.mixParam(MixParam.MIC_DUCK, settings.micDuck)
    }

    fun moveCrossfader(v: Float) {
        crossfader = v.coerceIn(-1f, 1f)
        Native.mixParam(MixParam.CROSSFADER, if (settings.reverseCrossfader) -crossfader else crossfader)
    }

    fun moveMaster(v: Float) {
        master = v.coerceIn(0f, 1f)
        // 0.8 on the dial is unity, the top adds 4 dB into the limiter.
        val x = master / 0.8f
        Native.mixParam(MixParam.MASTER, x * x)
    }

    fun curve(c: Int) {
        settings.curve = c
        Native.mixParam(MixParam.CURVE, c.toFloat())
    }

    fun pin(deck: Int) {
        pinned = deck
        Native.mixParam(MixParam.PINNED_LEADER, deck.toFloat())
    }

    fun phonesMode(mode: Int) {
        settings.phonesMode = mode
        Native.mixParam(MixParam.PHONES_MODE, mode.toFloat())
    }

    fun turnPhones(v: Float) {
        phonesGain = v.coerceIn(0f, 1f)
        settings.phonesGain = phonesGain
        Native.mixParam(MixParam.PHONES_GAIN, phonesGain * phonesGain * 1.5f)
    }

    fun turnPhonesMix(v: Float) {
        phonesMix = v.coerceIn(0f, 1f)
        settings.phonesMix = phonesMix
        Native.mixParam(MixParam.PHONES_MIX, phonesMix)
    }

    fun turnMic(v: Float) {
        micGain = v.coerceIn(0f, 1f)
        Native.mixParam(MixParam.MIC_GAIN, micGain * micGain * 2f)
    }

    fun duck(v: Float) {
        settings.micDuck = v
        Native.mixParam(MixParam.MIC_DUCK, v)
    }

    fun turnSampler(v: Float) {
        samplerGain = v.coerceIn(0f, 1f)
        Native.mixParam(MixParam.SAMPLER_GAIN, samplerGain * samplerGain * 1.25f)
    }

    fun turnPiano(v: Float) {
        pianoGain = v.coerceIn(0f, 1f)
        Native.mixParam(MixParam.PIANO_GAIN, pianoGain * pianoGain * 1.25f)
    }
}
