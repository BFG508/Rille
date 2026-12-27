package app.rille.dj

import android.app.Application
import app.rille.dj.audio.Console
import app.rille.dj.audio.Focus
import app.rille.dj.audio.Native
import app.rille.dj.audio.PlaybackService
import app.rille.dj.data.Analyses
import app.rille.dj.data.Artwork
import app.rille.dj.data.Db
import app.rille.dj.data.Library
import app.rille.dj.data.Settings
import app.rille.dj.data.Audius
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Owns everything that outlives a screen. */
class RilleApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings by lazy { Settings(this) }
    val db by lazy { Db.open(this) }
    val audius by lazy { Audius(this) }
    val artwork by lazy { Artwork(this) }
    val library by lazy { Library(this, db, settings, audius, scope) }
    val analyses by lazy { Analyses(this, db, settings, library, scope) }
    val console by lazy { Console(this, settings, db, library, analyses, scope) }
    val midi by lazy { MidiHub(this, console) }
    private val focus by lazy { Focus(this, console) }

    override fun onCreate() {
        super.onCreate()
        // Loading the engine takes about as long as building everything else: do both at once.
        thread(name = "engine-load") { Native.warm() }
        console.start()
        console.onPlay = {
            focus.take()
            PlaybackService.start(this)
        }
        console.onIdle = {
            focus.give()
            if (!console.visible && !console.audible && !console.recorder.rolling) console.output.stop()
        }
        scope.launch {
            if (settings.seeded > 0) delay(350) // nothing below is needed to draw the first frames
            library.start()
            analyses.start()
            console.automix.start()
            midi.start()
        }
    }
}
