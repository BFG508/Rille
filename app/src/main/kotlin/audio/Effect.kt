package app.rille.dj.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** An effect unit. Types follow FxType in Fx.h. */
class Effect(val unit: Int) {
    var type by mutableIntStateOf(if (unit == 0) ECHO else REVERB)
        private set
    var latched by mutableStateOf(false)
        private set
    var held by mutableStateOf(false)
        private set
    var amount by mutableFloatStateOf(0.5f)
        private set
    var wet by mutableFloatStateOf(0.5f)
        private set
    var beats by mutableFloatStateOf(0.5f)
        private set
    /** Bits 0-3 decks, 4 sampler, 5 master. */
    var routing by mutableIntStateOf(if (unit == 0) 0b0101 else 0b1010)
        private set
    val on get() = latched || held

    fun restore() {
        choose(type)
        move(amount, wet)
        time(beats)
        Native.fxParam(unit, FxParam.MASK, routing.toFloat())
        Native.fxParam(unit, FxParam.ON, 0f)
    }

    fun choose(t: Int) {
        type = t
        Native.fxParam(unit, FxParam.TYPE, t.toFloat())
    }

    fun move(x: Float, y: Float) {
        amount = x.coerceIn(0f, 1f)
        wet = y.coerceIn(0f, 1f)
        Native.fxParam(unit, FxParam.AMOUNT, amount)
        Native.fxParam(unit, FxParam.WET, wet)
    }

    fun time(b: Float) {
        beats = b
        Native.fxParam(unit, FxParam.BEATS, b)
    }

    fun latch(v: Boolean) {
        latched = v
        send()
    }

    fun hold(v: Boolean) {
        held = v
        send()
    }

    private fun send() = Native.fxParam(unit, FxParam.ON, if (on) 1f else 0f)

    fun route(channel: Int) {
        routing = routing xor (1 shl channel)
        Native.fxParam(unit, FxParam.MASK, routing.toFloat())
    }

    /** Sends one deck through the unit, used by automatic transitions. */
    fun routeOnly(channel: Int) {
        routing = 1 shl channel
        Native.fxParam(unit, FxParam.MASK, routing.toFloat())
    }

    companion object {
        const val ECHO = 0
        const val REVERB = 3
        const val COUNT = 12
        /** Effects whose length is measured in beats. */
        val TIMED = setOf(0, 1, 2, 4, 5, 6, 7, 8)
        val BEATS = floatArrayOf(0.125f, 0.25f, 0.5f, 0.75f, 1f, 2f, 4f, 8f)
    }
}
