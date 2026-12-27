package app.rille.dj.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rille.dj.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Listens to library tracks without touching the decks. Plays through the headphones when there is a cue bus. */
class Preview(private val console: Console) {
    var uri by mutableStateOf<String?>(null)
        private set
    var sounding by mutableStateOf(false)
        private set
    private var job: Job? = null
    private var ticket = 0

    fun toggle(t: Track, at: Float = 0.3f) {
        if (uri == t.uri) stop() else start(t, at)
    }

    private fun start(t: Track, at: Float) {
        job?.cancel()
        Native.unload(SLOT)
        val mine = ++ticket
        uri = t.uri
        job = console.scope.launch {
            var opened: app.rille.dj.data.Opened? = null
            try {
                val o = console.library.open(t)
                opened = o
                console.aboutToPlay()
                val seconds = t.durationMs / 1000.0 * at
                val failed = java.util.concurrent.atomic.AtomicBoolean(false)
                // Decoding starts from the top, so begin at the start and jump once enough is ready.
                val handed = o
                opened = null
                launch(Dispatchers.IO) {
                    val h = AudioLoader.load(SLOT, mine, handed, seconds, 0, 0f, 0f, console.ramBudget, arrayOfNulls(1))
                    if (h != 0L) Native.analysisFree(h) else failed.set(true)
                }
                while (!failed.get()) {
                    console.frame.refresh()
                    if (console.frame.inPlace(SLOT, mine)) break
                    delay(15)
                }
                if (failed.get()) uri = null else Native.command(Op.PLAY, SLOT, 0.0, 0.0, 0)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                uri = null
            } finally {
                opened?.let { runCatching { android.os.ParcelFileDescriptor.adoptFd(it.fd).close() } }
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
