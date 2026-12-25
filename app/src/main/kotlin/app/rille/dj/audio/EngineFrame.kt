package app.rille.dj.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What the engine was doing at the last callback. Refreshed in place once per display frame, so
 * drawing never allocates. The layout is written by Native.snapshot in cpp/jni/Bridge.cpp.
 */
class EngineFrame {
    private val bytes: ByteBuffer = ByteBuffer.allocateDirect((HEAD + DECKS * STRIDE) * 8).order(ByteOrder.nativeOrder())
    private val d = bytes.asDoubleBuffer()

    fun refresh() = Native.snapshot(bytes)

    val masterL get() = d[1].toFloat()
    val masterR get() = d[2].toFloat()
    /** Gain applied by the limiter; below 1 it is working. */
    val limiter get() = d[3].toFloat()
    val leader get() = d[4].toInt()
    val masterBpm get() = d[5]
    val masterBeat get() = d[6]
    val pads get() = d[7].toLong()
    val load get() = d[8].toFloat()
    val sampleRate get() = d[9].toInt()
    val micLevel get() = d[10].toFloat()
    val recordedFrames get() = d[11].toLong()

    private fun at(deck: Int, field: Int) = d[HEAD + deck * STRIDE + field]

    fun flags(deck: Int) = at(deck, 0).toInt()
    fun has(deck: Int, flag: Int) = flags(deck) and flag != 0
    fun position(deck: Int) = at(deck, 1)
    fun framesPerSecond(deck: Int) = at(deck, 2)
    fun loopIn(deck: Int) = at(deck, 4)
    fun loopOut(deck: Int) = at(deck, 5)
    fun slipPosition(deck: Int) = at(deck, 6)
    fun cue(deck: Int) = at(deck, 7)
    fun bpm(deck: Int) = at(deck, 8)
    fun trackBpm(deck: Int) = at(deck, 9)
    fun beat(deck: Int) = at(deck, 10)
    fun levelL(deck: Int) = at(deck, 11).toFloat()
    fun levelR(deck: Int) = at(deck, 12).toFloat()
    fun ready(deck: Int) = at(deck, 13)
    fun total(deck: Int) = at(deck, 14)
    /** Offset from the original speed: 0.04 is +4 %. */
    fun tempo(deck: Int) = at(deck, 15).toFloat()
    fun phaseError(deck: Int) = at(deck, 16).toFloat()
    fun ended(deck: Int) = at(deck, 17).toInt()
    fun sourceRate(deck: Int) = at(deck, 18)
    /** Whether the track loaded with [ticket] is the one on the deck, and not the one before it. */
    fun inPlace(deck: Int, ticket: Int) = has(deck, LOADED) && at(deck, 19).toInt() == ticket

    /** The source frame leaving the speaker at [timeNs], so pictures and sound agree. */
    fun heard(deck: Int, timeNs: Long): Double {
        val speed = framesPerSecond(deck)
        val pos = position(deck)
        if (speed == 0.0) return pos
        // Never extrapolate further than a stalled stream could justify.
        val dt = ((timeNs - at(deck, 3)) * 1e-9).coerceIn(-0.6, 0.12)
        var p = pos + speed * dt
        if (flags(deck) and LOOPING != 0) {
            val a = loopIn(deck)
            val b = loopOut(deck)
            if (b > a) {
                if (p >= b) p = a + (p - a) % (b - a)
                else if (p < a && pos >= a && dt < 0) p = b - (a - p) % (b - a)
            }
        }
        return p
    }

    companion object {
        private const val HEAD = 16
        private const val STRIDE = 24
        private const val DECKS = 5

        const val LOADED = 1
        const val PLAYING = 1 shl 1
        const val CUEING = 1 shl 2
        const val LOOPING = 1 shl 3
        const val ROLLING = 1 shl 4
        const val SYNCED = 1 shl 5
        const val LEADER = 1 shl 6
        const val SCRATCHING = 1 shl 7
        const val REVERSED = 1 shl 8
        const val BUFFERING = 1 shl 9
        const val DECODING = 1 shl 10
        const val HAS_GRID = 1 shl 11
        const val MOVING = 1 shl 12
    }
}
