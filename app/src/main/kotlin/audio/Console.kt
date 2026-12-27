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
import app.rille.dj.data.Played
import app.rille.dj.data.Settings
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val audible: Boolean
        get() = playing || sampler.active != 0L || piano.held.isNotEmpty() || preview.sounding || output.micOn
    val hasCueBus: Boolean
        get() = settings.phonesMode in 1..3 || (settings.phonesMode == 4 && output.dualStatus == Output.DualStatus.Active)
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
        val (rate, _) = output.nativeFormat()
        Native.init(context.cacheDir.path, System.nanoTime())
        if (rate in 8_000..192_000) Native.setSampleRate(rate)
        decks.forEach { it.restore() }
        mixer.restore()
        effects.forEach { it.restore() }
        sampler.start()
        piano.restore()
        scope.launch {
            var sinceTended = Long.MAX_VALUE / 2
            while (true) {
                if (!visible) tick(System.nanoTime(), draw = false)
                if (sinceTended >= if (visible || playing) 500L else 8000L) {
                    output.tend()
                    sinceTended = 0
                }
                // On screen the display frames do the ticking, and this only wakes to tidy up.
                val nap = if (!visible && automix.active) 12L else if (visible) 250L else if (playing) 60L else 400L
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
