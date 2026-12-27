package app.rille.dj.data

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.audio.AudioLoader
import app.rille.dj.audio.Native
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Header of a stored analysis, in the order Native.analysisInfo returns it. */
class Facts(v: DoubleArray) {
    val bpm = v[0]
    val steady = v[1] > 0
    /** The grid was corrected by hand: the engine only claims full confidence for those. */
    val edited = v[2] == 1.0
    val key = v[3].toInt()
    val lufs = v[5].toFloat()
    val peak = v[6].toFloat()
    val sampleRate = v[7].toInt()
    val frames = v[8]
    val firstSound = v[9]
}

/** Stores what the engine measures and works through the library in the background. */
class Analyses(context: Context, private val db: Db, private val settings: Settings, private val library: Library, private val scope: CoroutineScope) {
    private val dir = File(context.filesDir, "analysis").apply { mkdirs() }
    private val cores = Runtime.getRuntime().availableProcessors()
    private val lowRam = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
    private val workers = Executors.newFixedThreadPool(3) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "analysis")
    }.asCoroutineDispatcher()

    /** Set by the console: while something plays, only one spare core is used. */
    @Volatile var busy = false

    var pending by mutableIntStateOf(0)
        private set
    var running by mutableStateOf(false)
        private set
    private var job: Job? = null

    private fun file(id: Long) = File(dir, "$id.scr")

    fun open(id: Long): Long = file(id).let { if (it.exists()) Native.analysisLoad(it.path) else 0L }

    /** The stored analysis if it still counts. A forgotten one only does when its grid was corrected by hand. */
    fun current(t: Track): Long {
        val h = open(t.id)
        if (h == 0L || t.analysed != 0 || Native.analysisInfo(h)?.let(::Facts)?.edited == true) return h
        Native.analysisFree(h)
        return 0L
    }

    suspend fun store(trackId: Long, handle: Long, facts: Facts) {
        withContext(Dispatchers.IO) {
            Native.analysisSave(handle, file(trackId).path)
            val wave = Native.analysisWave(handle) ?: ByteArray(0)
            db.tracks().analysed(
                trackId, facts.bpm.toFloat(), facts.steady, facts.key, facts.lufs, facts.peak, overview(wave),
                (facts.frames / facts.sampleRate.coerceAtLeast(1) * 1000).toLong(),
            )
        }
    }

    fun start() {
        scope.launch { db.tracks().pendingCount().collectLatest { n ->
            pending = n
            if (n > 0 && settings.autoAnalyse) resume()
        } }
    }

    fun resume() {
        if (job?.isActive == true) return
        Native.stopAnalysis(false)
        job = scope.launch {
            running = true
            try {
                while (isActive) {
                    val width = if (busy || lowRam || cores <= 4) 1 else 3
                    val batch = db.tracks().pending(width)
                    if (batch.isEmpty()) break
                    coroutineScope { batch.map { async(workers) { analyse(it) } }.awaitAll() }
                }
            } finally {
                running = false
            }
        }
    }

    fun pause() {
        Native.stopAnalysis(true)
        job?.cancel()
        running = false
    }

    private suspend fun analyse(t: Track) {
        val source = try {
            library.open(t)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            db.tracks().unreadable(t.id)
            return
        }
        val (lo, hi) = settings.bpmLimits()
        var ownedFd = source.fd
        val h = try {
            val toHand = source
            ownedFd = -1
            withContext(workers) { AudioLoader.analyse(toHand, lo, hi) }
        } finally {
            if (ownedFd >= 0) runCatching { android.os.ParcelFileDescriptor.adoptFd(ownedFd).close() }
        }
        if (h == 0L) {
            if (currentCoroutineContext().isActive) db.tracks().unreadable(t.id)
            return
        }
        val kept = withContext(Dispatchers.IO) { withEditedGrid(t.id, h) }
        try {
            val best = if (kept != 0L) kept else h
            Native.analysisInfo(best)?.let { store(t.id, best, Facts(it)) }
        } finally {
            Native.analysisFree(h)
            if (kept != 0L) Native.analysisFree(kept)
        }
    }

    /** Measuring a track again does not undo what was corrected by hand, unless the audio is another. */
    private fun withEditedGrid(id: Long, fresh: Long): Long {
        val old = open(id)
        if (old == 0L) return 0L
        try {
            val a = Native.analysisInfo(old)?.let(::Facts) ?: return 0L
            val b = Native.analysisInfo(fresh)?.let(::Facts) ?: return 0L
            if (!a.edited || a.sampleRate != b.sampleRate || a.frames != b.frames) return 0L
            return Native.analysisRegrid(fresh, Native.analysisGrid(old) ?: return 0L)
        } finally {
            Native.analysisFree(old)
        }
    }

    companion object {
        const val OVERVIEW = 120

        /** Thumbnail of the waveform for list rows: three bands per column. */
        fun overview(wave: ByteArray): ByteArray {
            val columns = wave.size / 3
            val out = ByteArray(OVERVIEW * 3)
            if (columns == 0) return out
            for (c in 0 until OVERVIEW) {
                val a = (c.toLong() * columns / OVERVIEW).toInt()
                val b = ((c + 1L) * columns / OVERVIEW).toInt().coerceIn(a + 1, columns)
                for (band in 0..2) {
                    var sum = 0
                    var i = a
                    while (i < b) {
                        sum += wave[i * 3 + band].toInt() and 0xff
                        i++
                    }
                    out[c * 3 + band] = (sum / (b - a)).toByte()
                }
            }
            return out
        }
    }
}
