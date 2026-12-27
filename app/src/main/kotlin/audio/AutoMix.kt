package app.rille.dj.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import app.rille.dj.data.Key
import app.rille.dj.data.Track
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** How two tracks relate, from a DJ's point of view. */
object Match {
    /** Tempo change needed to play [a] at the speed of [b], allowing half and double time. */
    fun stretch(a: Float, b: Float): Float {
        if (!a.isFinite() || !b.isFinite() || a <= 0f || b <= 0f) return Float.NaN
        var r = b / a
        while (r > 1.42f) r /= 2
        while (r < 0.71f) r *= 2
        return r - 1
    }

    /** Lower is better. */
    fun cost(t: Track, bpm: Float, key: Int, now: Long): Float {
        val s = stretch(t.bpm, bpm)
        val tempo = if (s.isNaN()) 6f else abs(s) * 60f
        val harmony = when (Key.distance(t.key, key)) {
            0 -> 0f
            1 -> 0.5f
            2 -> 2.5f
            99 -> 2f
            else -> 4f
        }
        val hours = (now - t.playedAt) / 3_600_000f
        return tempo + harmony + if (hours < 6) 8f else 0f
    }
}

enum class MixStyle { Blend, Filter, Echo, Cut }

/** Mixes on its own: either one transition on request or a whole queue. */
class AutoMix(private val console: Console) {
    val queue = mutableStateListOf<Track>()
    var auto by mutableStateOf(false)
        private set
    var keepGoing by mutableStateOf(true)
    var progress by mutableFloatStateOf(-1f)
        private set
    /** Seconds until the next automatic transition, or -1. */
    var countdown by mutableIntStateOf(-1)
        private set
    var incoming by mutableStateOf<Deck?>(null)
        private set

    private var move: Move? = null
    private var ramp: Ramp? = null
    val active get() = auto || move != null || ramp != null

    private class Move(val from: Deck, val to: Deck, val style: MixStyle, val beats: Double, val start: Double, val onGrid: Boolean) {
        var running = false
        var startedNs = 0L
        var swapped = false
        val origin = if (from.side <= 0) -1f else 1f
        val level = from.fader
        /** Where the crossfader was left by the last step. */
        var cross = Float.NaN
        var echoPrev: EchoState? = null
    }

    private class EchoState(val type: Int, val beats: Float, val amount: Float, val wet: Float, val mask: Int, val latched: Boolean)

    /** After a transition the new track glides back to its own tempo. */
    private class Ramp(val deck: Deck, val trackId: Long?, val from: Float, val startNs: Long, val seconds: Float) {
        var ledNs = startNs
        var lastSet = from
    }

    /** Songs that this set has already played, so none comes back under another file name. */
    private val heard = HashSet<String>()

    /** Brings back the queue of the last session and keeps it saved from then on. */
    fun start() {
        console.scope.launch {
            val saved = console.settings.queue.split(',').mapNotNull(String::toLongOrNull)
            if (saved.isNotEmpty()) {
                val known = console.library.catalogue.first { it.tracks.isNotEmpty() }.byId
                if (queue.isEmpty()) queue.addAll(saved.mapNotNull(known::get))
            }
            snapshotFlow { queue.map { it.id } }.collect { ids -> console.settings.queue = ids.filter { it > 0 }.joinToString(",") }
        }
    }

    fun enqueue(t: Track) = put(t, queue.size)
    fun playNext(t: Track) = put(t, 0)

    private fun put(t: Track, at: Int) {
        queue.add(at, t)
        // Online tracks need a row of their own to be found again next time.
        if (t.id == 0L) console.scope.launch {
            val row = console.library.adopt(t)
            val i = queue.indexOfFirst { it.id == 0L && it.uri == t.uri }
            if (i >= 0) queue[i] = row
        }
    }

    /** Orders the queue so that each track follows the one it blends best with. */
    fun arrange() {
        val left = queue.toMutableList()
        if (left.size < 2) return
        val out = ArrayList<Track>(left.size)
        var at = playingDeck()?.track ?: left.removeAt(0).also(out::add)
        while (left.isNotEmpty()) {
            at = left.minBy { Match.cost(it, at.bpm, at.key, Long.MAX_VALUE) }
            left -= at
            out += at
        }
        queue.clear()
        queue.addAll(out)
    }

    fun toggleAuto() {
        auto = !auto
        countdown = -1
        heard.clear()
        if (!auto && move?.running != true) cancel()
    }

    /** Runs one transition to the other deck at the next bar. */
    fun mixNow() {
        if (move != null) {
            cancel()
            return
        }
        val from = playingDeck() ?: return
        val to = partner(from)
        val t = if (!to.loaded || to.isSpent) next(from) else null
        if (t != null) {
            to.load(t) {
                console.scope.launch {
                    // Wait briefly for the grid so style and sync reflect the actual BPM.
                    var waited = 0
                    while (to.grid == null && to.stage == Stage.Decoding && waited < 40) {
                        kotlinx.coroutines.delay(50)
                        waited++
                    }
                    if (to.loaded && move == null) begin(from, to, immediately = true)
                }
            }
        } else if (to.loaded) {
            begin(from, to, immediately = true)
        }
    }

    /**
     * Still holding the track that the last transition left behind. A deck goes on reporting that it plays for a moment after being
     * stopped, so right after the transition that says nothing; later on it means that someone started it again.
     */
    private val Deck.isSpent get() = this === spent && track?.id == spentTrack && (!playing || System.nanoTime() - spentAt < 1_000_000_000L)

    private fun restoreEcho(m: Move) {
        val prev = m.echoPrev ?: return
        m.echoPrev = null
        console.effects[0].run {
            hold(false)
            choose(prev.type)
            time(prev.beats)
            move(prev.amount, prev.wet)
            for (ch in 0..5) {
                val want = (prev.mask ushr ch) and 1 != 0
                if (((routing ushr ch) and 1 != 0) != want) route(ch)
            }
            if (prev.latched) hold(true)
        }
    }

    fun cancel() {
        val m = move ?: return
        move = null
        progress = -1f
        incoming = null
        if (m.running) restore(m.from)
        restore(m.to)
        restoreEcho(m)
    }

    /** Someone took hold of the crossfader: leave everything where it is and get out of the way. */
    private fun handOver(m: Move) {
        move = null
        auto = false
        progress = -1f
        incoming = null
        restore(m.from)
        restore(m.to)
        restoreEcho(m)
    }

    private fun playingDeck(): Deck? = console.decks.take(2).filter { it.playing }.maxByOrNull { d ->
        val cross = console.mixer.crossfader * if (d.side < 0) -1 else 1
        d.fader + cross
    }

    private fun partner(d: Deck) = console.decks[if (d.index == 0) 1 else 0]

    private fun next(from: Deck): Track? {
        if (queue.isNotEmpty()) return queue.removeAt(0)
        if (!keepGoing) return null
        val t = from.track ?: return null
        val now = System.currentTimeMillis()
        val out = partner(from).track
        heard += t.song
        if (out != null) heard += out.song
        val bpm = if (from.bpm > 0) from.bpm else t.bpm
        val key = if (from.soundingKey >= 0) from.soundingKey else t.key
        val all = console.library.catalogue.value.tracks.filter { it.song != t.song && it.analysed != 2 && it.durationMs > 60_000 }
        // Once everything has had its turn, start over.
        val pool = all.filter { it.song !in heard }.ifEmpty { heard.clear(); all.filter { it.id != out?.id } }
        return pool.minByOrNull { Match.cost(it, bpm, key, now) + if (it.artist.isNotEmpty() && it.artist == t.artist) 1.5f else 0f }
    }

    private val Track.song get() = match.ifEmpty { uri }

    private fun style(from: Deck, to: Deck): MixStyle {
        val chosen = MixStyle.entries[console.settings.mixStyle.coerceIn(0, 3)]
        val s = Match.stretch(to.track?.bpm ?: 0f, from.bpm)
        // Too far apart to beat-match without sounding wrong: leave on an echo instead.
        return if ((s.isNaN() || abs(s) > 0.13f) && chosen != MixStyle.Cut) MixStyle.Echo else chosen
    }

    private fun begin(from: Deck, to: Deck, immediately: Boolean) {
        console.frame.refresh()
        val style = style(from, to)
        val grid = from.grid
        val s = Match.stretch(to.track?.bpm ?: 0f, from.bpm)
        val stretchOk = !s.isNaN() && abs(s) <= 0.13f
        val onGrid = grid != null && to.grid != null && style != MixStyle.Echo && stretchOk
        val beats = if (style == MixStyle.Cut) 4.0 else if (style == MixStyle.Echo) 8.0 else console.settings.mixBeats.toDouble()
        val now = if (grid != null) grid.beatAt(console.frame.position(from.index)) else 0.0
        val start = if (grid == null) 0.0 else if (immediately) ceil(now / 4.0 + 0.05) * 4.0 else exit(from, beats)
        if (onGrid && !to.synced) to.toggleSync()
        to.flattenEq()
        if (style == MixStyle.Blend && onGrid) to.turnEq(0, -1f)
        if (style == MixStyle.Filter) to.turnFilter(-0.75f)
        // Same level as the track it replaces, whatever that was.
        to.moveFader(if (from.fader > 0.25f) from.fader else 1f)
        move = Move(from, to, style, beats, start, grid != null)
        incoming = to
        progress = 0f
    }

    /** The beat to start leaving on: the outro if there is one, always on a phrase. */
    private fun exit(from: Deck, beats: Double): Double {
        val grid = from.grid ?: return 0.0
        val end = grid.beatAt(console.frame.total(from.index)) - 2
        val outro = from.sections.lastOrNull { it.kind == 5 }?.beat ?: from.sections.lastOrNull { it.kind == 4 && it.beat > end * 0.7 }?.beat
        val latest = floor((end - beats) / 4).coerceAtLeast(0.0) * 4
        return if (outro != null && outro > end * 0.5) min(outro, latest) else latest
    }

    fun step(nowNs: Long) {
        ramp?.let { r ->
            val userMoved = abs(r.deck.tempo - r.lastSet) > 0.01f
            if (r.deck.track?.id != r.trackId || userMoved) {
                ramp = null
            } else {
                val p = ((nowNs - r.startNs) * 1e-9f / r.seconds).coerceAtMost(1f)
                if (r.deck.playing && r.deck.leader) {
                    r.ledNs = nowNs
                    val nextTempo = r.from * (1 - p)
                    r.lastSet = nextTempo
                    r.deck.changeTempo(nextTempo)
                    if (p >= 1f) ramp = null
                } else if (nowNs - r.ledNs > 2_000_000_000L) {
                    // A moment without the lead is normal while it is handed over or the audio output restarts. Longer means that somebody took it.
                    ramp = null
                }
            }
        }
        val m = move
        if (m != null) advance(m, nowNs)
        else if (auto) plan()
    }

    /** Keeps the idle deck loaded with the next track and schedules the transition. */
    private var autoStartAt = 0L

    private fun plan() {
        val from = playingDeck()
        if (from == null) {
            countdown = -1
            if (System.nanoTime() - autoStartAt < 1_000_000_000L) return
            val d = console.decks[0]
            if (console.decks.take(2).any { it.stage == Stage.Decoding || it.stage == Stage.Fetching }) return
            val t = if (queue.isNotEmpty()) queue.removeAt(0) else d.track?.takeIf { d.loaded } ?: console.library.catalogue.value.tracks.filter { it.durationMs > 60_000 }.randomOrNull()
            if (t == null) {
                auto = false
                return
            }
            console.mixer.moveCrossfader(if (d.side <= 0) -1f else 1f)
            d.moveFader(1f)
            autoStartAt = System.nanoTime()
            if (d.track?.uri == t.uri && d.loaded) d.play() else d.load(t) { d.play() }
            return
        }
        val to = partner(from)
        if (from.stage != Stage.Ready) return
        // A deck that has been played already, or an empty one, gets the next track.
        if (to.stage == Stage.Empty || to.stage == Stage.Failed || to.isSpent) {
            spent = null
            val t = next(from)
            if (t == null) {
                auto = false
                return
            }
            to.load(t)
            return
        }
        if (to.stage != Stage.Ready) return
        begin(from, to, immediately = false)
    }

    private var spent: Deck? = null
    private var spentTrack: Long? = null
    private var spentAt = 0L

    private fun advance(m: Move, nowNs: Long) {
        val f = console.frame
        val from = m.from
        if (!m.running) {
            if (!from.playing) {
                // The user stopped the music; wait quietly in auto mode, give up otherwise.
                if (!auto) cancel()
                return
            }
            val beat = if (m.onGrid) from.grid?.beatAt(f.position(from.index)) ?: 0.0 else m.start
            val perSecond = max(0.5f, from.bpm / 60f)
            countdown = ((m.start - beat) / perSecond).toInt().coerceAtLeast(0)
            val left = (f.total(from.index) - f.position(from.index)) / from.sampleRate
            val due = if (m.onGrid) beat >= m.start - 0.04 else left < 10 || !auto
            if (!due) return
            m.running = true
            m.startedNs = nowNs
            countdown = -1
            if (m.style == MixStyle.Echo) {
                console.effects[0].run {
                    m.echoPrev = EchoState(type, beats, amount, wet, routing, latched)
                    choose(Effect.ECHO)
                    time(0.75f)
                    move(0.62f, 0.7f)
                    routeOnly(from.index)
                    hold(true)
                }
            } else {
                m.to.play()
            }
            m.cross = console.mixer.crossfader
            return
        }
        if (!m.cross.isNaN() && abs(console.mixer.crossfader - m.cross) > 0.03f) {
            handOver(m)
            return
        }
        val seconds = m.beats * 60.0 / max(60f, if (m.to.playing) m.to.bpm else from.bpm)
        val p = ((nowNs - m.startedNs) * 1e-9 / seconds).toFloat().coerceIn(0f, 1f)
        progress = p
        val cross = { x: Float ->
            console.mixer.moveCrossfader(m.origin * (1 - 2 * x))
            m.cross = console.mixer.crossfader
        }
        when (m.style) {
            MixStyle.Blend -> {
                cross(smooth(p))
                if (p >= 0.5f && !m.swapped) {
                    m.swapped = true
                    m.to.turnEq(0, 0f)
                    from.turnEq(0, -1f)
                }
            }
            MixStyle.Filter -> {
                cross(smooth(p))
                from.turnFilter(0.85f * p)
                m.to.turnFilter(-0.75f * max(0f, 1 - p * 2))
            }
            MixStyle.Echo -> if (p >= 0.5f && !m.swapped) {
                // One bar of echo, then the outgoing deck drops out and only its tail remains.
                m.swapped = true
                from.moveFader(0f)
                if (m.to.synced) m.to.toggleSync()
                from.pause()
                cross(1f)
                m.to.play()
            }
            MixStyle.Cut -> cross(1f)
        }
        if (p >= 1f) finish(m, nowNs)
    }

    private fun finish(m: Move, nowNs: Long) {
        m.from.pause()
        restore(m.from)
        m.to.turnEq(0, 0f)
        m.to.turnFilter(0f)
        if (m.style == MixStyle.Echo) {
            restoreEcho(m)
            m.from.moveFader(m.level)
            if (console.settings.autoSync && !m.from.synced) m.from.toggleSync()
            if (console.settings.autoSync && !m.to.synced) m.to.toggleSync()
        }
        console.mixer.moveCrossfader(-m.origin)
        spent = m.from
        spentTrack = m.from.track?.id
        spentAt = System.nanoTime()
        move = null
        progress = -1f
        incoming = null
        val t = m.to.tempo
        if (auto && abs(t) > 0.002f) ramp = Ramp(m.to, m.to.track?.id, t, nowNs, 16f + abs(log2(1 + t)) * 300f)
    }

    private fun restore(d: Deck) = d.flattenEq()

    private fun smooth(x: Float) = x * x * (3 - 2 * x)
}
