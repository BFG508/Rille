package app.rille.dj

import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.audio.Console
import kotlin.math.abs

/** What a physical control can do. [deck] is null for mixer-wide functions. */
enum class Act(val perDeck: Boolean, val continuous: Boolean = false) {
    Play(true), Cue(true), Sync(true), Fader(true, true), Tempo(true, true), Trim(true, true), High(true, true), Mid(true, true), Low(true, true),
    Filter(true, true), Phones(true), Jog(true, true), JogTouch(true), Loop4(true), LoopHalf(true), LoopDouble(true), LoopToggle(true),
    Cue1(true), Cue2(true), Cue3(true), Cue4(true), Cue5(true), Cue6(true), Cue7(true), Cue8(true), Keylock(true), Load(true),
    Crossfader(false, true), Master(false, true), PhonesMix(false, true), PhonesGain(false, true), Fx1(false), Fx1Amount(false, true), Fx1Wet(false, true),
    Fx2(false), Fx2Amount(false, true), Fx2Wet(false, true), Pad1(false), Pad2(false), Pad3(false), Pad4(false), Pad5(false), Pad6(false), Pad7(false), Pad8(false),
    Browse(false, true), MixNow(false), Record(false),
}

data class Target(val act: Act, val deck: Int)

/** Turns MIDI from USB or Bluetooth controllers into console moves. Bindings are learnt, one touch each. */
class MidiHub(private val context: Context, private val console: Console) {
    val devices = mutableStateListOf<String>()
    val bindings = mutableStateMapOf<Target, Int>()
    var learning by mutableStateOf<Target?>(null)
    /** Moves the selection in the library list. */
    var onBrowse: ((Int) -> Unit)? = null
    var onLoad: ((Int) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val lookup = HashMap<Int, Target>()
    private val engaged = HashMap<Target, Boolean>()
    private val lastValue = HashMap<Target, Float>()
    private val centred = HashMap<Target, Boolean>()
    private val travel = DoubleArray(4)
    private val touching = BooleanArray(4)
    private val msbs = HashMap<Int, Int>()

    fun start() {
        for (line in console.settings.midiMap.split('\n')) {
            val p = line.split('=')
            val act = p.getOrNull(0)?.let { n -> Act.entries.firstOrNull { it.name == n } } ?: continue
            bind(Target(act, p.getOrNull(1)?.toIntOrNull() ?: continue), p.getOrNull(2)?.toIntOrNull() ?: continue, save = false)
        }
        if (Build.VERSION.SDK_INT >= 23 && context.packageManager.hasSystemFeature("android.software.midi")) listen()
    }

    @RequiresApi(23)
    private fun listen() {
        val manager = context.getSystemService(Context.MIDI_SERVICE) as? MidiManager ?: return
        val open = HashMap<Int, MidiDevice>()
        val pending = HashSet<Int>()
        val names = HashMap<Int, String>()
        fun name(i: MidiDeviceInfo) = i.properties.getString(MidiDeviceInfo.PROPERTY_NAME) ?: i.properties.getString(MidiDeviceInfo.PROPERTY_PRODUCT) ?: "MIDI"
        fun attach(i: MidiDeviceInfo) {
            if (i.outputPortCount == 0 || i.id in open || !pending.add(i.id)) return
            manager.openDevice(i, { d ->
                if (!pending.remove(i.id)) {
                    runCatching { d?.close() }
                    return@openDevice
                }
                if (d == null) return@openDevice
                val label = name(i)
                open[i.id] = d
                names[i.id] = label
                devices += label
                for (port in 0 until i.outputPortCount) d.openOutputPort(port)?.connect(Parser())
            }, main)
        }
        @Suppress("DEPRECATION")
        manager.registerDeviceCallback(object : MidiManager.DeviceCallback() {
            override fun onDeviceAdded(info: MidiDeviceInfo) = attach(info)
            override fun onDeviceRemoved(info: MidiDeviceInfo) {
                pending.remove(info.id)
                open.remove(info.id)?.let { runCatching { it.close() } }
                names.remove(info.id)?.let { devices.remove(it) }
            }
        }, main)
        @Suppress("DEPRECATION")
        manager.devices.forEach(::attach)
    }

    /** Splits the byte stream into messages; running status included. */
    @RequiresApi(23)
    private inner class Parser : MidiReceiver() {
        private var status = 0
        private var first = -1

        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            for (i in offset until offset + count) {
                val b = msg[i].toInt() and 0xff
                when {
                    b >= 0xf8 -> Unit
                    b >= 0xf0 -> status = 0
                    b >= 0x80 -> {
                        status = b
                        first = -1
                    }
                    status == 0 -> Unit
                    first < 0 && status and 0xf0 != 0xc0 && status and 0xf0 != 0xd0 -> first = b
                    else -> {
                        val a = if (first < 0) b else first
                        first = -1
                        val s = status
                        main.post { handle(s, a, b) }
                    }
                }
            }
        }
    }

    internal fun handle(status: Int, a: Int, b: Int) {
        val kind = status and 0xf0
        val channel = status and 0x0f
        val note = kind == 0x90 || kind == 0x80
        if (!note && kind != 0xb0 && kind != 0xe0) return
        val code = (if (note) 0x1000 else if (kind == 0xe0) 0x3000 else 0x2000) or (channel shl 7) or if (kind == 0xe0) 0 else a
        val pressed = kind == 0x90 && b > 0 || kind == 0xb0 && b >= 64
        val value = if (kind == 0xe0) (b * 128 + a) / 16383f else b / 127f
        learning?.let { t ->
            if (pressed || t.act.continuous) {
                bind(t, code, save = true)
                learning = null
            }
            return
        }
        // High-resolution controls send their low bits 32 numbers above the coarse value.
        if (kind == 0xb0 && a in 32..63 && lookup.containsKey(code - 32) && !lookup.containsKey(code)) {
            val coarse = lookup.getValue(code - 32)
            if (coarse.act.continuous) msbs[code - 32]?.let { fire(coarse, (it * 128 + b) / 16383f, b, true) }
            return
        }
        if (kind == 0xb0) msbs[code] = b
        lookup[code]?.let { fire(it, value, b, pressed); return }
        // What controls nothing else plays the piano while it is on screen.
        val piano = console.piano
        if (piano.open) when {
            note -> if (pressed) piano.down(a, value) else piano.up(a)
            kind == 0xb0 && a == SUSTAIN_PEDAL -> piano.pedal(pressed)
        }
    }

    fun bind(t: Target, code: Int, save: Boolean) {
        lookup.remove(code)?.let { bindings.remove(it) }
        bindings.remove(t)?.let { lookup.remove(it) }
        lookup[code] = t
        bindings[t] = code
        if (save) store()
    }

    fun forget(t: Target) {
        bindings.remove(t)?.let { lookup.remove(it) }
        store()
    }

    fun forgetAll() {
        bindings.clear()
        lookup.clear()
        store()
    }

    private fun store() {
        console.settings.midiMap = bindings.entries.joinToString("\n") { "${it.key.act.name}=${it.key.deck}=${it.value}" }
    }

    fun describe(code: Int): String {
        val ch = (code shr 7 and 0x0f) + 1
        val n = code and 0x7f
        return when (code shr 12) {
            1 -> "Note $n · $ch"
            2 -> "CC $n · $ch"
            else -> "Pitch · $ch"
        }
    }

    /** Absolute knobs only take over once they pass the on-screen value, so nothing jumps. */
    private fun takeover(t: Target, v: Float, current: Float): Boolean {
        val last = lastValue.put(t, v)
        if (engaged[t] == true && abs(v - current) < 0.12f) return true
        val crossed = last != null && (last - current) * (v - current) <= 0
        val ok = crossed || abs(v - current) < 0.05f
        engaged[t] = ok
        return ok
    }

    private fun fire(t: Target, v: Float, raw: Int, pressed: Boolean) {
        val deckIndex = t.deck.coerceIn(0, 3)
        val d = console.decks[deckIndex]
        fun knob(current: Float, set: (Float) -> Unit) {
            if (takeover(t, v, (current + 1) / 2)) set(if (abs(v - 0.5f) < 0.006f) 0f else v * 2 - 1)
        }
        fun level(current: Float, set: (Float) -> Unit) {
            if (takeover(t, v, current)) set(v)
        }
        when (t.act) {
            Act.Play -> if (pressed) d.toggle()
            Act.Cue -> if (pressed) d.cueDown() else d.cueUp()
            Act.Sync -> if (pressed) d.toggleSync()
            Act.Fader -> level(d.fader, d::moveFader)
            Act.Trim -> knob(d.trim, d::turnTrim)
            Act.High -> knob(d.high) { d.turnEq(2, it) }
            Act.Mid -> knob(d.mid) { d.turnEq(1, it) }
            Act.Low -> knob(d.low) { d.turnEq(0, it) }
            Act.Filter -> knob(d.filter, d::turnFilter)
            Act.Tempo -> {
                val range = console.settings.tempoRange / 100f
                knob((d.tempo / range).coerceIn(-1f, 1f)) { d.changeTempo(it * range) }
            }
            Act.Phones -> if (pressed) d.togglePfl()
            Act.JogTouch -> if (pressed) {
                travel[deckIndex] = 0.0
                touching[deckIndex] = true
                d.grab()
            } else {
                touching[deckIndex] = false
                d.letGo()
            }
            Act.Jog -> jog(t, d, raw)
            Act.Loop4 -> if (pressed) d.loop(4.0)
            Act.LoopHalf -> if (pressed) d.loopScale(0.5)
            Act.LoopDouble -> if (pressed) d.loopScale(2.0)
            Act.LoopToggle -> if (pressed) d.loopToggle()
            Act.Cue1, Act.Cue2, Act.Cue3, Act.Cue4, Act.Cue5, Act.Cue6, Act.Cue7, Act.Cue8 -> {
                val slot = t.act.ordinal - Act.Cue1.ordinal
                if (pressed) d.cuePress(slot) else d.cueRelease(slot)
            }
            Act.Keylock -> if (pressed) d.toggleKeylock()
            Act.Load -> if (pressed) onLoad?.invoke(t.deck)
            Act.Crossfader -> knob(console.mixer.crossfader, console.mixer::moveCrossfader)
            Act.Master -> level(console.mixer.master, console.mixer::moveMaster)
            Act.PhonesMix -> level(console.mixer.phonesMix, console.mixer::turnPhonesMix)
            Act.PhonesGain -> level(console.mixer.phonesGain, console.mixer::turnPhones)
            Act.Fx1 -> if (pressed) console.effects[0].run { latch(!latched) }
            Act.Fx2 -> if (pressed) console.effects[1].run { latch(!latched) }
            Act.Fx1Amount -> console.effects[0].run { level(amount) { move(it, wet) } }
            Act.Fx1Wet -> console.effects[0].run { level(wet) { move(amount, it) } }
            Act.Fx2Amount -> console.effects[1].run { level(amount) { move(it, wet) } }
            Act.Fx2Wet -> console.effects[1].run { level(wet) { move(amount, it) } }
            Act.Pad1, Act.Pad2, Act.Pad3, Act.Pad4, Act.Pad5, Act.Pad6, Act.Pad7, Act.Pad8 -> {
                val slot = t.act.ordinal - Act.Pad1.ordinal
                if (pressed) console.sampler.down(slot) else console.sampler.up(slot)
            }
            Act.Browse -> onBrowse?.invoke(ticks(t, raw))
            Act.MixNow -> if (pressed) console.automix.mixNow()
            Act.Record -> if (pressed) console.recorder.toggle()
        }
    }

    /** Wheels count either from zero in two's complement or around 64; the first turns tell which. */
    private fun ticks(t: Target, raw: Int): Int {
        if (raw in 57..71 && raw != 64) centred.getOrPut(t) { true }
        else if (raw in 1..20 || raw in 108..127) centred.getOrPut(t) { false }
        if (raw == 64 && centred[t] != false) return 0
        return if (centred[t] == true) raw - 64 else if (raw < 64) raw else raw - 128
    }

    private fun jog(t: Target, d: app.rille.dj.audio.Deck, raw: Int) {
        val deckIndex = t.deck.coerceIn(0, 3)
        val n = ticks(t, raw)
        if (touching[deckIndex]) {
            travel[deckIndex] += n * d.sampleRate * 1.8 / TICKS_PER_TURN
            d.drag(System.nanoTime(), travel[deckIndex])
        } else {
            d.bend(n * 0.006f)
            main.removeCallbacks(relax[deckIndex])
            main.postDelayed(relax[deckIndex], 60)
        }
    }

    private val relax = Array(4) { i -> Runnable { console.decks[i].bend(0f) } }

    private companion object {
        const val SUSTAIN_PEDAL = 64
        const val TICKS_PER_TURN = 256.0
    }
}
