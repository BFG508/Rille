package app.rille.dj.audio

import android.app.ActivityManager
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.data.Analyses
import app.rille.dj.data.Db
import app.rille.dj.data.Library
import app.rille.dj.data.Pad
import app.rille.dj.data.Played
import app.rille.dj.data.Settings
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

/** Everything on stage: four decks, mixer, effects, sampler, recorder. */
class Console(
    val context: Context,
    val settings: Settings,
    val db: Db,
    val library: Library,
    val analyses: Analyses,
    val scope: CoroutineScope,
) {
    val frame = EngineFrame()
    val output = Output(context, settings, scope)
    val mixer = Mixer(settings)
    val decks = List(4) { Deck(it, this) }
    val effects = List(2) { Effect(it) }
    val sampler = SamplerBank(this)
    val piano = Piano(this)
    val recorder = Tape(this)
    val automix = AutoMix(this)
    val preview = Preview(this)

    /** Time of the frame being drawn. Reading it while drawing redraws on every display refresh. */
    val clock = mutableLongStateOf(0L)
    /** The deck shown on each side when four are in use. */
    var left by mutableIntStateOf(0)
    var right by mutableIntStateOf(1)
    var playing by mutableStateOf(false)
        private set
    var masterBpm by mutableFloatStateOf(0f)
        private set
    /** Ran just before anything starts to sound: audio focus, service. */
    var onPlay: (() -> Unit)? = null
    /** Ran when nothing has played for a while with the app out of sight. */
    var onIdle: () -> Unit = {}
    @Volatile var visible = false

    val ramBudget: Long = run {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        (info.totalMem / 10).coerceIn(48L shl 20, 512L shl 20)
    }

    fun start() {
        val (rate, burst) = output.nativeFormat()
        Native.init(context.cacheDir.path, rate, burst)
        decks.forEach { it.restore() }
        mixer.restore()
        effects.forEach { it.restore() }
        sampler.start()
        piano.restore()
        scope.launch {
            var sinceTended = Long.MAX_VALUE / 2
            while (true) {
                if (!visible || automix.active) tick(System.nanoTime(), draw = false)
                if (sinceTended >= if (visible || playing) 500L else 8000L) {
                    output.tend()
                    sinceTended = 0
                }
                // On screen the display frames do the ticking, and this only wakes to tidy up.
                val nap = if (automix.active) 12L else if (visible) 250L else if (playing) 60L else 400L
                sinceTended += nap
                delay(nap)
            }
        }
    }

    /** Nothing moves: no deck turning, no level falling. The screen can rest. */
    var still = false
        private set
    private var signature = 0.0
    private var quietFrames = 0

    /** Called once per display frame while the console is on screen. */
    fun tick(now: Long, draw: Boolean = true) {
        frame.refresh()
        var sum = frame.masterL.toDouble() + frame.masterR + frame.limiter + frame.pads * 1e3
        var moving = frame.masterL > 0.002f || frame.micLevel > 0.002f || frame.pads != 0L
        for (i in 0..4) {
            moving = moving || frame.has(i, EngineFrame.MOVING or EngineFrame.SCRATCHING)
            sum += frame.position(i) * (i + 1) + frame.flags(i) * 1e-3 + frame.ready(i) + frame.levelL(i) + frame.cue(i) * 0.31 + frame.loopOut(i) * 0.17
        }
        quietFrames = if (moving || sum != signature) 0 else quietFrames + 1
        signature = sum
        still = quietFrames > 12 && !automix.active
        for (d in decks) d.mirror(frame, now)
        val any = decks.any { it.playing }
        if (any != playing) {
            playing = any
            analyses.busy = any
        }
        val m = (frame.masterBpm * 10).toInt() / 10f
        val shown = if (frame.leader >= 0) decks[frame.leader].bpm else m
        if (abs(shown - masterBpm) > 0.004f) masterBpm = shown
        sampler.mirror(frame)
        recorder.mirror(frame)
        preview.mirror(frame)
        if (automix.active) automix.step(now)
        // Pictures appear about a frame and a half after they are drawn.
        if (draw && quietFrames <= 12) clock.longValue = now + 12_000_000L
    }

    fun remember() {
        settings.lastDecks = decks.joinToString(",") { (it.track?.id ?: 0L).toString() }
    }

    /** Puts back what was on the decks, stopped, unless something is there already. */
    suspend fun recall() {
        val ids = settings.lastDecks.split(',').map { it.toLongOrNull() ?: 0L }
        for ((d, id) in decks.zip(ids)) {
            if (id == 0L || d.stage != Stage.Empty) continue
            val t = withContext(Dispatchers.IO) { db.tracks().get(id) } ?: continue
            if (d.stage == Stage.Empty) d.load(t)
        }
    }

    fun aboutToPlay() {
        output.ensure()
        onPlay?.invoke()
    }

    fun stopAll() {
        decks.forEach { it.pause() }
        Native.command(Op.PADS_STOP, 0, 0.0, 0.0, 0)
        piano.stop()
        preview.stop()
    }

    fun anyoneElsePlaying(d: Deck) = decks.any { it !== d && it.playing }

    /** The deck another one should be compared with: the leader, or whichever is playing. */
    fun reference(d: Deck?): Deck? = decks.firstOrNull { it !== d && it.leader } ?: decks.firstOrNull { it !== d && it.playing } ?: decks.firstOrNull { it !== d && it.loaded }

    /** Where the next track should go: an empty deck, else a silent one. */
    fun freeDeck(): Deck {
        val on = if (settings.fourDecks) decks else decks.take(2)
        return on.firstOrNull { it.stage == Stage.Empty } ?: on.firstOrNull { !it.playing } ?: on.minByOrNull { it.fader } ?: decks[0]
    }

    fun played(d: Deck) {
        val t = d.track ?: return
        recorder.note(t)
        if (t.id == 0L) return
        val at = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) {
            db.tracks().played(t.id, at)
            db.lists().log(Played(trackId = t.id, playedAt = at, deck = d.index))
        }
    }
}

/** Listens to library tracks without touching the decks. Plays through the headphones when there is a cue bus. */
class Preview(private val console: Console) {
    var uri by mutableStateOf<String?>(null)
        private set
    var sounding by mutableStateOf(false)
        private set
    private var job: kotlinx.coroutines.Job? = null
    private var ticket = 0

    fun toggle(t: app.rille.dj.data.Track, at: Float = 0.3f) {
        if (uri == t.uri) stop() else start(t, at)
    }

    private fun start(t: app.rille.dj.data.Track, at: Float) {
        job?.cancel()
        Native.unload(SLOT)
        val mine = ++ticket
        uri = t.uri
        job = console.scope.launch {
            try {
                val o = console.library.open(t)
                console.aboutToPlay()
                val seconds = t.durationMs / 1000.0 * at
                // Decoding starts from the top, so begin at the start and jump once enough is ready.
                launch(Dispatchers.IO) { Native.load(SLOT, mine, o.fd, o.offset, o.length, seconds, 0, 0f, 0f, console.ramBudget, arrayOfNulls(1)).let { if (it != 0L) Native.analysisFree(it) } }
                while (true) {
                    console.frame.refresh()
                    if (console.frame.inPlace(SLOT, mine)) break
                    delay(15)
                }
                Native.command(Op.PLAY, SLOT, 0.0, 0.0, 0)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                uri = null
            }
        }
    }

    fun stop() {
        job?.cancel()
        Native.unload(SLOT)
        uri = null
    }

    fun mirror(f: EngineFrame) {
        sounding = f.has(SLOT, EngineFrame.PLAYING)
    }

    private companion object {
        const val SLOT = 4
    }
}

class SamplerBank(private val console: Console) {
    val pads = androidx.compose.runtime.mutableStateListOf<Pad?>().apply { repeat(SLOTS) { add(null) } }
    var active by mutableLongStateOf(0L)
        private set
    var quantize by mutableStateOf(true)
        private set

    fun start() {
        console.scope.launch {
            val dao = console.db.pads()
            var stored = withContext(Dispatchers.IO) { dao.all() }
            if (stored.isEmpty()) {
                stored = FACTORY
                withContext(Dispatchers.IO) { dao.put(stored) }
            }
            for (p in stored) pads[p.slot] = p
            for (p in stored) load(p)
        }
    }

    private suspend fun load(p: Pad): Boolean = withContext(Dispatchers.IO) {
        try {
            val o = when {
                p.uri.startsWith("asset:") -> console.library.asset(p.uri.substring(6))
                else -> android.os.ParcelFileDescriptor.open(java.io.File(p.uri), android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { Opened(it) }
            }
            Native.padParam(p.slot, PadParam.GAIN, p.gain)
            Native.padParam(p.slot, PadParam.MODE, p.mode.toFloat())
            Native.padParam(p.slot, PadParam.BPM, p.bpm)
            Native.loadPad(p.slot, o.fd, o.offset, o.length)
        } catch (_: Exception) {
            false
        }
    }

    private fun Opened(p: android.os.ParcelFileDescriptor) = p.statSize.let { app.rille.dj.data.Opened(p.detachFd(), 0, it) }

    fun down(slot: Int) {
        if (pads[slot] == null) return
        console.aboutToPlay()
        Native.command(Op.PAD_DOWN, slot, 0.0, 0.0, 0)
    }

    fun up(slot: Int) = Native.command(Op.PAD_UP, slot, 0.0, 0.0, 0)
    fun stop() = Native.command(Op.PADS_STOP, 0, 0.0, 0.0, 0)

    fun toggleQuantize() {
        quantize = !quantize
        Native.mixParam(MixParam.SAMPLER_QUANTIZE, if (quantize) 1f else 0f)
    }

    /** Copies the chosen sound into the app so it survives the original being moved. */
    fun assign(slot: Int, uri: android.net.Uri, name: String) {
        console.scope.launch {
            val file = java.io.File(java.io.File(console.context.filesDir, "pads").apply { mkdirs() }, "$slot-${System.currentTimeMillis()}")
            val ok = withContext(Dispatchers.IO) {
                runCatching { console.context.contentResolver.openInputStream(uri)!!.use { i -> file.outputStream().use { o -> i.copyTo(o) } } }.isSuccess
            }
            if (!ok) return@launch
            put(Pad(slot, file.path, name.substringBeforeLast('.').take(24)))
        }
    }

    fun put(p: Pad, reload: Boolean = true) {
        pads[p.slot] = p
        console.scope.launch {
            withContext(Dispatchers.IO) { console.db.pads().put(p) }
            if (reload) {
                if (!load(p)) remove(p.slot)
            } else {
                Native.padParam(p.slot, PadParam.GAIN, p.gain)
                Native.padParam(p.slot, PadParam.MODE, p.mode.toFloat())
                Native.padParam(p.slot, PadParam.BPM, p.bpm)
            }
        }
    }

    fun remove(slot: Int) {
        val p = pads[slot] ?: return
        pads[slot] = null
        Native.clearPad(slot)
        console.scope.launch(Dispatchers.IO) {
            console.db.pads().remove(slot)
            if (!p.uri.startsWith("asset:")) java.io.File(p.uri).delete()
        }
    }

    fun mirror(f: EngineFrame) {
        val m = f.pads
        if (m != active) active = m
    }

    companion object {
        const val SLOTS = 32
        private val NAMES = listOf(
            "01-horn" to 0, "02-siren" to 1, "03-laser" to 0, "04-riser" to 0, "05-drop" to 0, "06-impact" to 0, "07-scratch" to 0, "08-rewind" to 0,
            "09-kick" to 0, "10-kick-808" to 0, "11-snare" to 0, "12-clap" to 0, "13-hat" to 0, "14-open-hat" to 0, "15-crash" to 0, "16-tom" to 0,
            "17-loop-hats" to 2, "18-loop-shaker" to 2, "19-loop-congas" to 2, "20-loop-drums" to 2, "21-loop-bass" to 2, "22-loop-chords" to 2,
            "23-loop-ambience" to 2, "24-loop-roll" to 2,
        )

        /** Long one-shots. Everything that has to land on the beat stays lossless. */
        private val COMPRESSED = setOf("01-horn", "02-siren", "04-riser", "05-drop", "06-impact", "15-crash")

        /** Factory pads carry no name of their own: the UI translates them by slot. */
        val FACTORY = NAMES.mapIndexed { i, (file, mode) -> Pad(i, "asset:kit/$file.${if (file in COMPRESSED) "mp3" else "flac"}", "", mode, 1f, if (mode == 2) 125f else 0f) }
    }
}
