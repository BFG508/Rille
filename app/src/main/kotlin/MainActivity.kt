package app.rille.dj

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.focus.focusProperties
import androidx.core.content.IntentCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.rille.dj.audio.Stage
import app.rille.dj.data.Source
import app.rille.dj.ui.AutomixSheet
import app.rille.dj.ui.Booth
import app.rille.dj.ui.DeckSheet
import app.rille.dj.ui.HelpPage
import app.rille.dj.ui.Ink
import app.rille.dj.ui.LibraryScreen
import app.rille.dj.ui.MenuSheet
import app.rille.dj.ui.MidiPage
import app.rille.dj.ui.Nav
import app.rille.dj.ui.Place
import app.rille.dj.ui.RecordingsPage
import app.rille.dj.ui.SettingsPage
import app.rille.dj.ui.Shelf
import app.rille.dj.ui.RilleTheme
import app.rille.dj.ui.Tab
import app.rille.dj.ui.Welcome
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val app get() = application as RilleApp
    private val nav by lazy { Nav(app) }

    private var launchedWithFile = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        if (Build.VERSION.SDK_INT in 28..29) window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        window.decorView.post { fastest() }
        bare()
        setContent { RilleTheme(app) { Root(nav) } }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.console.visible = true
                app.console.output.ensure()
                try {
                    launch { snapshotFlow { app.settings.keepAwake }.collect { on -> if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } }
                    snapshotFlow { app.settings.orientation }.collect { o ->
                        requestedOrientation = when (o) {
                            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                    }
                } finally {
                    app.console.visible = false
                    // Silent and out of sight: let the audio hardware sleep.
                    if (!app.console.audible && !app.console.recorder.rolling) app.console.output.stop()
                }
            }
        }
        if (savedInstanceState == null) receive(intent)
        warmUp()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        window.decorView.post { fastest() }
    }

    /** The decks as they were left; on the very first run both demos, so there is something to touch straight away. */
    private fun warmUp() {
        val console = app.console
        if (console.decks.any { it.stage != Stage.Empty }) return
        lifecycleScope.launch {
            if (app.settings.seeded > 1) {
                delay(120) // the first frame goes first
                console.recall()
                return@launch
            }
            val demos = app.library.catalogue.first { c -> c.tracks.count { it.source == Source.DEMO } >= 2 }.tracks.filter { it.source == Source.DEMO }
            val start = if (launchedWithFile) 1 else 0
            demos.forEachIndexed { idx, t ->
                val d = console.decks.getOrNull(start + idx) ?: return@forEachIndexed
                if (d.stage == Stage.Empty && idx < 2) d.load(t)
            }
            app.settings.seeded = 2
        }
    }

    /** Picks the highest refresh rate the panel offers at its current resolution. */
    private fun fastest() {
        if (Build.VERSION.SDK_INT < 23) return
        @Suppress("DEPRECATION")
        val display = (if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return
        val now = display.mode
        val best = display.supportedModes.filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }.maxByOrNull { it.refreshRate } ?: return
        if (best.modeId != now.modeId) window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent?) {
        if (BuildConfig.DEBUG) intent?.getStringExtra("go")?.split(' ')?.forEach(::jump)
        val file = when {
            intent?.action == Intent.ACTION_VIEW -> intent.data
            intent?.action == Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, android.net.Uri::class.java)
            else -> null
        } ?: return
        launchedWithFile = true
        app.scope.launch { app.library.import(file)?.let { app.console.decks[0].load(it) } }
    }

    /** Debug builds only: `--es go "tab:Loops"` and so on, to visit every screen from a script. */
    private fun jump(to: String) {
        val (what, arg) = (to + ":").split(':')
        val c = app.console
        when (what) {
            "tab" -> { nav.go(Place.Booth); nav.tab = Tab.valueOf(arg) }
            "shelf" -> { nav.go(Place.Library); nav.show(Shelf.valueOf(arg)) }
            "query" -> nav.query = arg
            "deck" -> nav.open(if (arg.isEmpty()) null else c.decks[arg.toInt()])
            "track" -> nav.trackSheet = app.library.catalogue.value.tracks.getOrNull(arg.toIntOrNull() ?: -1)
            "load" -> arg.split(',').let { (d, t) -> app.library.catalogue.value.tracks.getOrNull(t.toInt())?.let { c.decks[d.toInt()].load(it) } }
            "play" -> c.decks[arg.toInt()].play()
            "pause" -> c.decks.forEach { it.pause() }
            "seek" -> arg.split(',').let { (d, s) -> c.decks[d.toInt()].seek(s.toDouble() * c.decks[d.toInt()].sampleRate) }
            "queue" -> arg.split(',').forEach { i -> app.library.catalogue.value.tracks.getOrNull(i.toInt())?.let(c.automix::enqueue) }
            "auto" -> c.automix.toggleAuto()
            "four" -> app.settings.fourDecks = arg == "1"
            "phones" -> c.mixer.phonesMode(arg.toInt())
            else -> { nav.open(null); nav.trackSheet = null; nav.go(Place.valueOf(what)) }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) bare()
    }

    /** No system bars. Swiping one in by accident in the middle of a mix is worse than having to pull it down. */
    private fun bare() = WindowCompat.getInsetsController(window, window.decorView).run {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }

    // --- keyboard ------------------------------------------------------------------------------------

    // Lint takes this for a private androidx method; it is the public one of Activity.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val onBooth = nav.place == Place.Booth && nav.deckSheet == null
        return (onBooth && currentFocus?.onCheckIsTextEditor() != true && shortcut(event)) || super.dispatchKeyEvent(event)
    }

    /** Left hand on deck A, right hand on deck B, laid out like the decks themselves. */
    private fun shortcut(e: KeyEvent): Boolean {
        if (e.isCtrlPressed || e.isAltPressed || e.isMetaPressed) return false
        val down = e.action == KeyEvent.ACTION_DOWN
        if (e.repeatCount > 0) return e.keyCode in KEYS
        val c = app.console
        val a = c.decks[c.left]
        val b = c.decks[c.right]
        when (e.keyCode) {
            KeyEvent.KEYCODE_S -> if (down) a.toggle()
            KeyEvent.KEYCODE_K -> if (down) b.toggle()
            KeyEvent.KEYCODE_A -> if (down) a.cueDown() else a.cueUp()
            KeyEvent.KEYCODE_J -> if (down) b.cueDown() else b.cueUp()
            KeyEvent.KEYCODE_D -> if (down) a.toggleSync()
            KeyEvent.KEYCODE_L -> if (down) b.toggleSync()
            KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_E, KeyEvent.KEYCODE_R -> LEFT.indexOf(e.keyCode).let { if (down) a.cuePress(it) else a.cueRelease(it) }
            KeyEvent.KEYCODE_U, KeyEvent.KEYCODE_I, KeyEvent.KEYCODE_O, KeyEvent.KEYCODE_P -> RIGHT.indexOf(e.keyCode).let { if (down) b.cuePress(it) else b.cueRelease(it) }
            KeyEvent.KEYCODE_F -> if (down) a.loop(4.0)
            KeyEvent.KEYCODE_H -> if (down) b.loop(4.0)
            KeyEvent.KEYCODE_M -> if (down) c.automix.mixNow()
            KeyEvent.KEYCODE_COMMA -> if (down) c.mixer.moveCrossfader(c.mixer.crossfader - 0.125f)
            KeyEvent.KEYCODE_PERIOD -> if (down) c.mixer.moveCrossfader(c.mixer.crossfader + 0.125f)
            else -> return false
        }
        return true
    }

    private companion object {
        val LEFT = listOf(KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_E, KeyEvent.KEYCODE_R)
        val RIGHT = listOf(KeyEvent.KEYCODE_U, KeyEvent.KEYCODE_I, KeyEvent.KEYCODE_O, KeyEvent.KEYCODE_P)
        val KEYS = LEFT + RIGHT + listOf(
            KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_J, KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_H, KeyEvent.KEYCODE_M,
        )
    }
}

@Composable
private fun Root(nav: Nav) {
    val app = app.rille.dj.ui.LocalApp.current
    val console = app.console
    // The heartbeat of the interface: one engine snapshot per display frame, and none while all is still.
    LaunchedEffect(Unit) {
        while (true) {
            withFrameNanos { console.tick(it) }
            if (console.still) delay(48)
        }
    }
    BackHandler(nav.place != Place.Booth) { nav.back() }
    val page = nav.place in setOf(Place.Library, Place.Settings, Place.Recordings, Place.Midi, Place.Help)
    val covered = page || nav.place != Place.Booth || nav.deckSheet != null
    val lastPage = remember { androidx.compose.runtime.mutableStateOf(Place.Library) }
    if (page) lastPage.value = nav.place
    Box(Modifier.fillMaxSize().background(Ink.lacquer)) {
        Box(
            Modifier.fillMaxSize()
                .focusProperties { canFocus = !covered }
                .let { if (covered) it.semantics { } else it },
        ) { Booth(nav) }
        AnimatedVisibility(page, enter = slideInVertically(tween(190)) { it / 12 } + fadeIn(tween(120)), exit = slideOutVertically(tween(150)) { it / 12 } + fadeOut(tween(120))) {
            when (if (page) nav.place else lastPage.value) {
                Place.Library -> LibraryScreen(nav)
                Place.Settings -> SettingsPage(nav)
                Place.Recordings -> RecordingsPage(nav)
                Place.Midi -> MidiPage(nav)
                else -> HelpPage(nav)
            }
        }
        when (nav.place) {
            Place.Menu -> MenuSheet(nav)
            Place.Automix -> AutomixSheet(nav)
            Place.Welcome -> Welcome(nav)
            else -> Unit
        }
        nav.deckSheet?.let { DeckSheet(it, nav) }
    }
}
