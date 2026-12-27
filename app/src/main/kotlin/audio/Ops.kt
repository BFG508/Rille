package app.rille.dj.audio

/** Command ids understood by the engine (enum Op in Engine.h). */
object Op {
    const val PLAY = 0
    const val PAUSE = 1
    const val TOGGLE = 2
    const val CUE_DOWN = 3
    const val CUE_UP = 4
    const val SET_CUE = 5
    const val SEEK = 6
    const val BEAT_JUMP = 7
    const val AUTO_LOOP = 8
    const val SET_LOOP = 9
    const val LOOP_IN = 10
    const val LOOP_OUT = 11
    const val LOOP_EXIT = 12
    const val LOOP_RESIZE = 13
    const val LOOP_MOVE = 14
    const val RELOOP = 15
    const val ROLL_START = 16
    const val ROLL_END = 17
    const val REVERSE = 18
    const val CENSOR = 19
    const val SPINBACK = 20
    const val PLATTER_DOWN = 21
    const val PLATTER_UP = 22
    const val SYNC = 23
    const val SLIP_RELEASE = 24
    const val PAD_DOWN = 25
    const val PAD_UP = 26
    const val PADS_STOP = 27
    const val KEY_DOWN = 28
    const val KEY_UP = 29
    const val KEYS_STOP = 30
}

object DeckParam {
    const val TEMPO = 0
    const val KEY_SHIFT = 1
    const val BEND = 2
    const val START_SEC = 3
    const val BRAKE_SEC = 4
    const val KEYLOCK = 5
    const val SLIP = 6
    const val QUANTIZE = 7
    const val CLICK = 8
    const val SYNC_BEATS = 9
    const val TRIM = 20
    const val AUTO_GAIN = 21
    const val LOW = 22
    const val MID = 23
    const val HIGH = 24
    const val FILTER = 25
    const val FADER = 26
    const val SIDE = 27
    const val PFL = 28
    const val RESONANCE = 29
}

object MixParam {
    const val CROSSFADER = 0
    const val CURVE = 1
    const val MASTER = 2
    const val SAMPLER_GAIN = 3
    const val SAMPLER_PFL = 4
    const val PHONES_MODE = 5
    const val PHONES_GAIN = 6
    const val PHONES_MIX = 7
    const val PINNED_LEADER = 8
    const val MIC_GAIN = 9
    const val MIC_DUCK = 10
    const val SAMPLER_QUANTIZE = 11
    const val PIANO_GAIN = 12
    const val PIANO_SOUND = 13
    const val PIANO_SUSTAIN = 14
}

object FxParam {
    const val TYPE = 0
    const val ON = 1
    const val AMOUNT = 2
    const val WET = 3
    const val BEATS = 4
    const val MASK = 5
}

object PadParam {
    const val GAIN = 0
    const val MODE = 1
    const val BPM = 2
}
