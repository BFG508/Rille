package app.rille.dj.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.data.Cue
import app.rille.dj.data.Facts
import app.rille.dj.data.Grid
import app.rille.dj.data.Key
import app.rille.dj.data.Section
import app.rille.dj.data.Track
import app.rille.dj.data.Wave
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Stage { Empty, Fetching, Decoding, Ready, Failed }

enum class Fault { Unreadable, Network, Missing }

/** One player: remembers what is loaded, mirrors the engine for the UI and turns gestures into commands. */
class Deck(val index: Int, private val console: Console) {
    val letter = "ABCD"[index].toString()

    var track by mutableStateOf<Track?>(null)
        private set
    var stage by mutableStateOf(Stage.Empty)
        private set
    var fault by mutableStateOf<Fault?>(null)
        private set
    var fetched by mutableFloatStateOf(0f)
        private set
    /** Play was pressed before there was anything to play: it starts by itself as soon as there is. */
    var eager by mutableStateOf(false)
        private set

    var wave by mutableStateOf<Wave?>(null)
        private set
    /** Bumped when more of [wave] is available. */
    var waveTick by mutableIntStateOf(0)
        private set
    var grid by mutableStateOf<Grid?>(null)
        private set
    var sections by mutableStateOf<List<Section>>(emptyList())
        private set
    val cues = mutableStateListOf<Cue?>().apply { repeat(CUES) { add(null) } }

    // Mirrors of the engine, written only when they change.
    var playing by mutableStateOf(false)
        private set
    var cueing by mutableStateOf(false)
        private set
    var looping by mutableStateOf(false)
        private set
    var rolling by mutableStateOf(false)
        private set
    var synced by mutableStateOf(false)
        private set
    var leader by mutableStateOf(false)
        private set
    var scratching by mutableStateOf(false)
        private set
    var reversed by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set
    var loopBeats by mutableDoubleStateOf(0.0)
        private set
    var hasLoop by mutableStateOf(false)
        private set
    /** Speed offset; 0.04 is +4 %. */
    var tempo by mutableFloatStateOf(0f)
        private set
    var bpm by mutableFloatStateOf(0f)
        private set
    /** Under half a minute left while playing. */
    var ending by mutableStateOf(false)
        private set

    var keylock by mutableStateOf(true)
        private set
    var quantize by mutableStateOf(true)
        private set
    var slip by mutableStateOf(false)
        private set
    var click by mutableStateOf(false)
        private set
    var keyShift by mutableIntStateOf(0)
        private set

    // Channel strip. Knobs run -1..1 with 0 flat.
    var trim by mutableFloatStateOf(0f)
        private set
    var low by mutableFloatStateOf(0f)
        private set
    var mid by mutableFloatStateOf(0f)
        private set
    var high by mutableFloatStateOf(0f)
        private set
    var filter by mutableFloatStateOf(0f)
        private set
    var fader by mutableFloatStateOf(1f)
        private set
    var side by mutableIntStateOf(if (index % 2 == 0) -1 else 1)
        private set
    var pfl by mutableStateOf(false)
        private set
    val kills = mutableStateListOf(false, false, false)

    private var job: Job? = null
    private var brakeJob: Job? = null
    private var ticket = 0
    private var session = 0
    private var heardSince = 0L
    private var logged = false
    var sampleRate = 44100
        private set
    val loaded get() = stage == Stage.Ready || stage == Stage.Decoding

    fun restore() {
        keylock = console.settings.keylock
        quantize = console.settings.quantize
        param(DeckParam.KEYLOCK, keylock)
        param(DeckParam.QUANTIZE, quantize)
        param(DeckParam.FADER, 1f)
        param(DeckParam.SIDE, side.toFloat())
        ramps()
        if (console.settings.autoSync) Native.command(Op.SYNC, index, 0.0, 0.0, 1)
    }

    fun ramps() {
        param(DeckParam.START_SEC, console.settings.startSec)
        param(DeckParam.BRAKE_SEC, console.settings.brakeSec)
        param(DeckParam.RESONANCE, console.settings.resonance)
        param(DeckParam.SYNC_BEATS, if (console.settings.syncBars) 4f else 1f)
    }

    private fun param(what: Int, v: Float) = Native.deckParam(index, what, v)
    private fun param(what: Int, v: Boolean) = Native.deckParam(index, what, if (v) 1f else 0f)
    private fun op(op: Int, a: Double = 0.0, b: Double = 0.0, i: Long = 0) = Native.command(op, index, a, b, i)

    // --- loading -----------------------------------------------------------------------------------

    fun load(chosen: Track, andThen: (() -> Unit)? = null) {
        val mine = ++ticket
        job?.cancel()
        Native.unload(index)
        reset()
        track = chosen
        stage = if (chosen.uri.startsWith("audius:")) Stage.Fetching else Stage.Decoding
        job = console.scope.launch {
            try {
                open(chosen, mine, andThen)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mine == ticket) {
                    fault = when {
                        chosen.uri.startsWith("audius:") -> Fault.Network
                        e is java.io.FileNotFoundException || e is SecurityException -> Fault.Missing
                        else -> Fault.Unreadable
                    }
                    stage = Stage.Failed
                    Native.unload(index)
                }
            }
        }
    }

    private suspend fun open(chosen: Track, mine: Int, andThen: (() -> Unit)?) {
        val t = withContext(Dispatchers.IO) { console.library.adopt(chosen) }
        track = t
        console.remember()
        val source = console.library.open(t) { fetched = it }
        var ownedFd = source.fd
        var known = 0L
        val facts: Facts?
        try {
            stage = Stage.Decoding
            known = withContext(Dispatchers.IO) { console.analyses.current(t) }
            facts = if (known != 0L) Native.analysisInfo(known)?.let(::Facts) else null
            val stored = withContext(Dispatchers.IO) { console.db.cues().of(t.id) }
            for (c in stored) if (c.slot in 0 until CUES) cues[c.slot] = c
            val mark = stored.firstOrNull { it.slot == MAIN_CUE }?.frame
            if (facts != null) {
                adopt(known, facts)
                wave = Native.analysisWave(known)?.let { Wave(it, it.size / 3, true) }
            } else {
                val secs = (if (t.durationMs > 0) t.durationMs / 1000L + 8L else 900L).coerceIn(10L, 6L * 3600L)
                wave = Wave(ByteArray((secs * Wave.RATE * 3L).toInt()), 0, false)
                if (t.lufs != 0f) param(DeckParam.AUTO_GAIN, levelling(t.lufs))
            }
            waveTick++
            if (console.settings.resetTempo && !(synced && console.anyoneElsePlaying(this))) applyTempo(0f)

            val start = when {
                facts != null && mark != null -> mark / facts.sampleRate
                facts != null && console.settings.startAtFirstBeat -> firstBeat(facts) / facts.sampleRate
                else -> 0.0
            }
            val watcher = console.scope.launch { if (facts == null) followWave(mine) }
            val (lo, hi) = console.settings.bpmLimits()
            val handle = try {
                console.scope.launch {
                    if (!awaitPlayable(mine) || mine != ticket) return@launch
                    console.frame.refresh()
                    mirror(console.frame, System.nanoTime())
                    andThen?.invoke()
                    if (eager) {
                        eager = false
                        play()
                    }
                }
                val handed = source
                ownedFd = -1
                withContext(Dispatchers.IO) {
                    AudioLoader.load(index, mine, handed, start, known, lo, hi, console.ramBudget, arrayOfNulls(1))
                }
            } finally {
                watcher.cancel()
                if (known != 0L) {
                    Native.analysisFree(known)
                    known = 0L
                }
            }
            if (mine != ticket || !isCurrent()) {
                if (handle != 0L) Native.analysisFree(handle)
                throw CancellationException()
            }
            if (handle == 0L) {
                fault = Fault.Unreadable
                stage = Stage.Failed
                withContext(Dispatchers.IO) { console.db.tracks().unreadable(t.id) }
                return
            }
            try {
                if (facts == null) {
                    val fresh = Facts(Native.analysisInfo(handle) ?: return)
                    adopt(handle, fresh)
                    wave = Native.analysisWave(handle)?.let { Wave(it, it.size / 3, true) }
                    waveTick++
                    // Nobody touched the deck while it was being measured: put it on the first beat.
                    console.frame.refresh()
                    if (!playing && !scratching && console.frame.position(index) < 1.0) {
                        val at = mark ?: if (console.settings.startAtFirstBeat) firstBeat(fresh) else 0.0
                        op(Op.SEEK, at)
                        op(Op.SET_CUE, at)
                    }
                    console.analyses.store(t.id, handle, fresh)
                    track = withContext(Dispatchers.IO) { console.db.tracks().get(t.id) } ?: t
                }
                stage = Stage.Ready
            } finally {
                Native.analysisFree(handle)
            }
        } finally {
            if (ownedFd >= 0) runCatching { android.os.ParcelFileDescriptor.adoptFd(ownedFd).close() }
            if (known != 0L) Native.analysisFree(known)
        }
    }

    private suspend fun isCurrent() = kotlin.coroutines.coroutineContext.isActive

    private suspend fun awaitPlayable(mine: Int): Boolean {
        while (mine == ticket && stage != Stage.Failed && stage != Stage.Empty) {
            console.frame.refresh()
            if (console.frame.inPlace(index, mine)) return true
            delay(12)
        }
        return false
    }

    private suspend fun followWave(mine: Int) {
        while (mine == ticket) {
            delay(60)
            var w = wave ?: return
            if (w.columns >= w.capacity - 600) {
                w = Wave(w.bytes.copyOf(w.bytes.size * 2), w.columns, false)
                wave = w
            }
            val n = Native.liveWave(index, w.columns, w.bytes, w.columns, w.capacity - w.columns)
            if (n > 0) {
                w.columns += n
                waveTick++
            }
        }
    }

    private fun adopt(handle: Long, f: Facts) {
        sampleRate = f.sampleRate
        grid = Native.analysisGrid(handle)?.takeIf { it.isNotEmpty() && f.bpm > 0 }?.let(::Grid)
        sections = Native.analysisSections(handle)?.let { s -> List(s.size / 3) { Section(s[it * 3], s[it * 3 + 1].toInt(), s[it * 3 + 2].toFloat()) } }.orEmpty()
        param(DeckParam.AUTO_GAIN, levelling(f.lufs))
    }

    private fun firstBeat(f: Facts): Double {
        val g = grid ?: return f.firstSound
        val b = kotlin.math.ceil(g.beatAt(f.firstSound) - 0.15)
        return g.frameAt(b).coerceAtLeast(0.0)
    }

    /** Brings every track to the same loudness, leaving room for two of them at once. */
    private fun levelling(lufs: Float) = if (console.settings.autoGain && lufs < -1f && lufs > -60f) 10f.pow((TARGET_LUFS - lufs) / 20f).coerceIn(0.3f, 2.4f) else 1f

    private fun reset() {
        fault = null
        fetched = 0f
        eager = false
        playing = false
        wave = null
        grid = null
        sections = emptyList()
        for (i in 0 until CUES) cues[i] = null
        transpose(0)
        click = false
        param(DeckParam.CLICK, false)
        logged = false
        heardSince = 0
        gate = -1
    }

    fun eject() {
        ticket++
        job?.cancel()
        Native.unload(index)
        reset()
        track = null
        stage = Stage.Empty
        console.remember()
    }

    // --- transport ---------------------------------------------------------------------------------

    private val opening get() = (stage == Stage.Fetching || stage == Stage.Decoding) && !console.frame.inPlace(index, ticket)

    fun toggle() {
        if (opening) {
            eager = !eager
            return
        }
        if (!loaded) return
        if (gate >= 0) {
            // Play while a cue is being auditioned: keep going when the finger leaves.
            gate = -1
            return
        }
        if (!playing || cueing) console.aboutToPlay()
        op(Op.TOGGLE)
    }

    fun play() {
        if (opening) eager = true
        if (!loaded || playing || eager) return
        console.aboutToPlay()
        op(Op.PLAY)
    }

    fun pause() = op(Op.PAUSE)

    fun cueDown() {
        if (!loaded) return
        console.aboutToPlay()
        op(Op.CUE_DOWN)
    }

    fun cueUp() {
        op(Op.CUE_UP)
        saveMainCue()
    }

    private fun saveMainCue() {
        val t = track ?: return
        console.scope.launch {
            delay(80)
            console.frame.refresh()
            val at = console.frame.cue(index)
            if (track?.id == t.id && t.id != 0L) withContext(Dispatchers.IO) { console.db.cues().put(Cue(t.id, MAIN_CUE, at)) }
        }
    }

    fun toggleSync() {
        op(Op.SYNC, i = if (synced) 0 else 1)
        synced = !synced
    }

    fun lead() = console.mixer.pin(if (console.mixer.pinned == index) -1 else index)

    /** With [keepPhase] it lands on the beat, and with [bars] on the same beat of the bar. */
    fun seek(frame: Double, keepPhase: Boolean = playing, bars: Boolean = false) = op(Op.SEEK, frame.coerceAtLeast(0.0), i = if (!keepPhase) 0 else if (bars) 2 else 1)

    fun jump(beats: Double) = op(Op.BEAT_JUMP, beats)

    fun reverse(on: Boolean) = op(Op.REVERSE, i = if (on) 1 else 0)
    fun censor(on: Boolean) = op(Op.CENSOR, i = if (on) 1 else 0)
    fun spinback() = op(Op.SPINBACK)
    fun brake() {
        brakeJob?.cancel()
        param(DeckParam.BRAKE_SEC, 1.4f)
        op(Op.PAUSE)
        brakeJob = console.scope.launch {
            delay(1600)
            param(DeckParam.BRAKE_SEC, console.settings.brakeSec)
        }
    }

    // --- tempo and key -----------------------------------------------------------------------------

    fun changeTempo(offset: Float) {
        val clamped = offset.coerceIn(-0.5f, 0.5f)
        val lead = console.frame.leader
        if (synced && !leader && lead in 0..3) {
            // Locked decks move as one: turn the leader by the same proportion without compounding against a stale mirror.
            val prev = (1f + tempo).coerceAtLeast(0.1f)
            val l = console.decks[lead]
            tempo = clamped
            l.applyTempo(((1f + l.tempo) * (1f + clamped) / prev - 1f).coerceIn(-0.5f, 0.5f))
        } else {
            applyTempo(clamped)
        }
    }

    private fun applyTempo(offset: Float) {
        tempo = offset
        param(DeckParam.TEMPO, offset)
    }

    /** Sets the tempo that makes this track play at [target] BPM. */
    fun changeBpm(target: Float) {
        val own = track?.bpm ?: return
        if (own > 0) changeTempo((target / own - 1).coerceIn(-0.5f, 0.5f))
    }

    fun bend(amount: Float) = param(DeckParam.BEND, amount)

    fun toggleKeylock() {
        keylock = !keylock
        param(DeckParam.KEYLOCK, keylock)
    }

    fun toggleQuantize() {
        quantize = !quantize
        param(DeckParam.QUANTIZE, quantize)
    }

    fun toggleSlip() {
        slip = !slip
        param(DeckParam.SLIP, slip)
        if (!slip) op(Op.SLIP_RELEASE)
    }

    fun toggleClick() {
        click = !click
        param(DeckParam.CLICK, click)
    }

    fun transpose(semitones: Int) {
        keyShift = semitones.coerceIn(-12, 12)
        param(DeckParam.KEY_SHIFT, keyShift.toFloat())
    }

    /** The key that is really sounding. */
    val soundingKey: Int
        get() {
            val k = track?.key ?: -1
            val ratio = (1f + tempo).coerceAtLeast(0.01f)
            val drift = if (keylock) 0 else (12 * log2(ratio)).roundToInt()
            return Key.shift(k, keyShift + drift)
        }

    /** Shifts pitch just enough to blend with the deck that leads. */
    fun matchKey() {
        if (keyShift != 0) {
            transpose(0)
            return
        }
        val other = console.reference(this) ?: return
        Key.shiftTo(track?.key ?: -1, other.soundingKey)?.let(::transpose)
    }

    // --- cues --------------------------------------------------------------------------------------

    private var gate = -1

    fun cuePress(slot: Int) {
        val t = track ?: return
        if (!loaded) return
        val c = cues[slot]
        if (c == null) {
            console.frame.refresh()
            val live = console.frame.position(index)
            val g = grid
            val stored = if (looping && !rolling) Cue(t.id, slot, console.frame.loopIn(index), console.frame.loopOut(index), colour = slot)
            else Cue(t.id, slot, if (quantize && g != null) g.nearest(live).coerceAtLeast(0.0) else live, colour = slot)
            cues[slot] = stored
            save(stored)
            return
        }
        if (playing && !cueing) {
            seek(c.frame, keepPhase = quantize)
            if (c.loopEnd > c.frame) op(Op.SET_LOOP, c.frame, c.loopEnd, 1)
        } else {
            console.aboutToPlay()
            seek(c.frame, keepPhase = false)
            if (c.loopEnd > c.frame) op(Op.SET_LOOP, c.frame, c.loopEnd, 1)
            op(Op.PLAY, i = 1)
            gate = slot
        }
    }

    fun cueRelease(slot: Int) {
        if (gate != slot) return
        gate = -1
        val c = cues[slot] ?: return
        op(Op.PAUSE)
        op(Op.SEEK, c.frame)
    }

    fun cueDelete(slot: Int) {
        val c = cues[slot] ?: return
        cues[slot] = null
        if (c.trackId != 0L) console.scope.launch(Dispatchers.IO) { console.db.cues().remove(c.trackId, slot) }
    }

    fun cueRename(slot: Int, name: String) {
        val c = cues[slot]?.copy(name = name.trim()) ?: return
        cues[slot] = c
        save(c)
    }

    /** Marks where each part of the track begins, on the pads that are still free. */
    fun cueParts(name: (Int) -> String) {
        val t = track ?: return
        val g = grid ?: return
        var slot = 0
        for (s in sections) {
            val at = g.frameAt(s.beat).coerceAtLeast(0.0)
            if (cues.any { it != null && abs(it.frame - at) < sampleRate * 0.2 }) continue
            while (slot < CUES && cues[slot] != null) slot++
            if (slot == CUES) return
            val c = Cue(t.id, slot, at, colour = slot, name = name(s.kind))
            cues[slot] = c
            save(c)
        }
    }

    private fun save(c: Cue) {
        if (c.trackId != 0L) console.scope.launch(Dispatchers.IO) { console.db.cues().put(c) }
    }

    // --- loops -------------------------------------------------------------------------------------

    fun loop(beats: Double) = op(Op.AUTO_LOOP, beats)
    fun loopIn() = op(Op.LOOP_IN)
    fun loopOut() = op(Op.LOOP_OUT)
    fun loopToggle() = op(if (looping) Op.LOOP_EXIT else Op.RELOOP)
    fun loopScale(factor: Double) = op(Op.LOOP_RESIZE, factor)
    fun loopMove(beats: Double) = op(Op.LOOP_MOVE, beats)
    fun roll(beats: Double) = op(Op.ROLL_START, beats)
    fun rollEnd() = op(Op.ROLL_END)

    // --- platter -----------------------------------------------------------------------------------

    fun grab() {
        if (!loaded) return
        session++
        op(Op.PLATTER_DOWN, i = session.toLong())
    }

    fun drag(timeNs: Long, frames: Double) = Native.jog(index, timeNs, frames, session)
    fun letGo() = op(Op.PLATTER_UP)

    // --- channel -----------------------------------------------------------------------------------

    fun moveFader(v: Float) {
        fader = v.coerceIn(0f, 1f)
        // Close to the taper of a long-throw fader: unity at the top, half way down is -12 dB.
        param(DeckParam.FADER, fader * fader)
    }

    fun turnTrim(v: Float) {
        trim = v.coerceIn(-1f, 1f)
        param(DeckParam.TRIM, 10f.pow(trim * 12f / 20f))
    }

    /** @param band 0 low, 1 mid, 2 high */
    fun turnEq(band: Int, v: Float) {
        val x = v.coerceIn(-1f, 1f)
        when (band) {
            0 -> low = x
            1 -> mid = x
            else -> high = x
        }
        sendEq(band)
    }

    private fun eq(band: Int) = when (band) {
        0 -> low
        1 -> mid
        else -> high
    }

    fun toggleKill(band: Int) {
        kills[band] = !kills[band]
        sendEq(band)
    }

    private fun sendEq(band: Int) {
        val x = eq(band)
        param(DeckParam.LOW + band, if (kills[band]) 0f else if (x <= 0) (1 + x) * (1 + x) else 10f.pow(x * 6f / 20f))
    }

    fun turnFilter(v: Float) {
        filter = v.coerceIn(-1f, 1f)
        param(DeckParam.FILTER, if (abs(filter) < 0.03f) 0f else filter)
    }

    fun togglePfl() {
        pfl = !pfl
        param(DeckParam.PFL, pfl)
    }

    fun assign(s: Int) {
        side = s
        param(DeckParam.SIDE, s.toFloat())
    }

    fun flattenEq() {
        for (b in 0..2) {
            kills[b] = false
            turnEq(b, 0f)
        }
        turnFilter(0f)
    }

    // --- grid editing ------------------------------------------------------------------------------

    /** Applies a corrected grid now and keeps it with the track. */
    fun regrid(g: Grid) {
        val t = track ?: return
        grid = g
        Native.setGrid(index, g.triples())
        console.scope.launch {
            withContext(Dispatchers.IO) {
                val h = console.analyses.open(t.id)
                if (h == 0L) return@withContext
                val edited = Native.analysisRegrid(h, g.triples())
                Native.analysisFree(h)
                if (edited != 0L) {
                    Native.analysisInfo(edited)?.let { console.analyses.store(t.id, edited, Facts(it)) }
                    Native.analysisFree(edited)
                }
            }
            withContext(Dispatchers.IO) { console.db.tracks().get(t.id) }?.let { if (track?.id == it.id) track = it }
        }
    }

    // --- per frame ---------------------------------------------------------------------------------

    fun mirror(f: EngineFrame, nowNs: Long) {
        val flags = f.flags(index)
        playing = flags and EngineFrame.PLAYING != 0
        cueing = flags and EngineFrame.CUEING != 0
        looping = flags and EngineFrame.LOOPING != 0
        rolling = flags and EngineFrame.ROLLING != 0
        synced = flags and EngineFrame.SYNCED != 0
        leader = flags and EngineFrame.LEADER != 0
        scratching = flags and EngineFrame.SCRATCHING != 0
        reversed = flags and EngineFrame.REVERSED != 0
        buffering = flags and EngineFrame.BUFFERING != 0
        if (flags and EngineFrame.LOADED == 0) {
            bpm = 0f
            hasLoop = false
            ending = false
            return
        }
        val rate = f.sourceRate(index)
        if (rate > 0) sampleRate = rate.roundToInt()
        val t = f.tempo(index)
        if (abs(t - tempo) > 0.00004f) tempo = t
        val b = (f.bpm(index) * 100).roundToInt() / 100f
        if (b != bpm) bpm = b
        val a = f.loopIn(index)
        val z = f.loopOut(index)
        hasLoop = z > a
        val length = if (z > a) (grid?.let { it.beatAt(z) - it.beatAt(a) } ?: ((z - a) / sampleRate * 2)) else 0.0
        if (abs(length - loopBeats) > 0.001) loopBeats = length
        ending = playing && !looping && f.total(index) > 0 && (f.total(index) - f.position(index)) / sampleRate / (1 + tempo) < 30

        // A track counts as played once the room has heard it for a while.
        val xfSide = console.mixer.crossfader * side
        if (playing && !cueing && fader > 0.1f && (side == 0 || xfSide > -0.95f)) {
            if (heardSince == 0L) heardSince = nowNs
            else if (!logged && nowNs - heardSince > 20_000_000_000L) {
                logged = true
                console.played(this)
            }
        } else {
            heardSince = 0L
        }
    }

    companion object {
        const val CUES = 8
        const val MAIN_CUE = -1
        const val TARGET_LUFS = -11f
    }
}
