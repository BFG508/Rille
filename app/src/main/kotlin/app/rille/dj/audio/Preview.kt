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
            } catch (e: CancellationException) {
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
