package app.rille.dj.ui

import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.rille.dj.BuildConfig
import app.rille.dj.R
import app.rille.dj.audio.Deck
import app.rille.dj.audio.Output
import app.rille.dj.audio.Stage
import app.rille.dj.data.Grid
import app.rille.dj.data.Key as MusicKey
import app.rille.dj.data.Recording
import app.rille.dj.data.Settings
import app.rille.dj.Act
import app.rille.dj.Target
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// --- deck options --------------------------------------------------------------------------------

@Composable
fun DeckSheet(deck: Deck, nav: Nav) {
    val app = LocalApp.current
    val ink = DECKS[deck.index].main
    val t = deck.track
    val scope = rememberCoroutineScope()
    var beats by remember(deck) { mutableStateOf(false) }
    if (beats && deck.grid != null) {
        GridSheet(deck) { beats = false }
        return
    }
    Sheet({ nav.open(null) }, t?.title ?: tr(R.string.deck_n, deck.letter)) {
        if (t != null) Label(
            listOfNotNull(t.artist.ifEmpty { null }, t.album.ifEmpty { null }, if (t.lufs < 0) "−%.1f LUFS".format(Locale.US, -t.lufs) else null).distinct().joinToString(" · "),
            Modifier.padding(horizontal = 20.dp), Type.small, Ink.faint, lines = 2,
        )
        Row(Modifier.padding(horizontal = 20.dp, vertical = 10.dp).height(48.dp), Arrangement.spacedBy(6.dp)) {
            val m = Modifier.weight(1f).height(48.dp)
            Key(tr(R.string.keylock), deck::toggleKeylock, m, deck.keylock, ink)
            Key(tr(R.string.quantize), deck::toggleQuantize, m, deck.quantize, ink)
            Key(tr(R.string.slip_mode), deck::toggleSlip, m, deck.slip, ink)
        }
        Row(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Label(tr(R.string.key), Modifier.widthIn(min = 42.dp, max = 64.dp), Type.body, Ink.soft)
            IconKey(Icons.minus, tr(R.string.key_down), { deck.transpose(deck.keyShift - 1) }, Modifier.size(44.dp, 48.dp), size = 18.dp)
            Snug(
                (MusicKey.label(deck.soundingKey, app.settings.keyNotation).ifEmpty { "–" }) + if (deck.keyShift != 0) " ${if (deck.keyShift > 0) "+" else "−"}${abs(deck.keyShift)}" else "",
                Modifier.weight(1f), Type.heading, keyInk(deck),
            )
            IconKey(Icons.plus, tr(R.string.key_up), { deck.transpose(deck.keyShift + 1) }, Modifier.size(44.dp, 48.dp), size = 18.dp)
            Key(tr(R.string.key_match), deck::matchKey, Modifier.widthIn(min = 68.dp, max = 92.dp).height(48.dp), deck.keyShift != 0, ink, enabled = deck.keyShift != 0 || app.console.reference(deck)?.soundingKey ?: -1 >= 0) { c ->
                Snug(tr(R.string.key_match), Modifier.padding(horizontal = 4.dp), Type.label, c)
            }
        }
        Row(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Label(tr(R.string.nudge), Modifier.width(76.dp), Type.body, Ink.soft)
            Key("−", { deck.bend(-0.03f) }, Modifier.weight(1f).height(48.dp), onUp = { deck.bend(0f) }, describe = tr(R.string.nudge_back), enabled = deck.playing)
            Key("+", { deck.bend(0.03f) }, Modifier.weight(1f).height(48.dp), onUp = { deck.bend(0f) }, describe = tr(R.string.nudge_forward), enabled = deck.playing)
        }
        Row(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            val m = Modifier.weight(1f).height(48.dp)
            Key(tr(R.string.reverse), { deck.censor(true) }, m, deck.reversed, ink, deck.playing, onUp = { deck.censor(false) })
            Key(tr(R.string.brake), deck::brake, m, enabled = deck.playing)
            Key(tr(R.string.spinback), deck::spinback, m, enabled = deck.playing)
        }
        Row(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Label(tr(R.string.crossfader), Modifier.width(76.dp), Type.body, Ink.soft)
            Choices(listOf(-1, 0, 1), deck.side, deck::assign, { if (it < 0) tr(R.string.side_left) else if (it > 0) tr(R.string.side_right) else tr(R.string.side_thru) }, Modifier.weight(1f))
        }
        SheetRow(tr(R.string.beat_grid), { beats = true }, Icons.wave, if (deck.grid == null) tr(R.string.grid_none) else tr(R.string.beat_grid_detail), enabled = deck.stage == Stage.Ready && deck.grid != null)
        val parts = listOf(R.string.part_intro, R.string.part_verse, R.string.part_build, R.string.part_drop, R.string.part_break, R.string.part_outro).map { tr(it) }
        SheetRow(tr(R.string.cue_parts), { deck.cueParts { parts.getOrElse(it) { "" } }; nav.tab = Tab.Cues; nav.open(null) }, Icons.flag, tr(R.string.cue_parts_detail), enabled = deck.sections.isNotEmpty())
        SheetRow(tr(R.string.flatten_eq), { deck.flattenEq(); deck.turnTrim(0f) }, Icons.sliders)
        if (t != null && t.id != 0L) SheetRow(tr(R.string.send_to_queue), { app.console.automix.enqueue(t); nav.open(null) }, Icons.queue)
        SheetRow(tr(R.string.load_another), { nav.open(null); nav.browse(deck) }, Icons.library)
        SheetRow(tr(R.string.eject), { scope.launch { deck.eject() }; nav.open(null) }, Icons.eject, if (deck.playing) tr(R.string.eject_playing) else null, danger = deck.playing)
    }
}

/** Corrects the beat grid by ear and eye: the click plays on every grid beat. */
@Composable
private fun GridSheet(deck: Deck, onClose: () -> Unit) {
    val app = LocalApp.current
    val console = app.console
    val ink = DECKS[deck.index].main
    val g = deck.grid ?: return
    var typing by remember { mutableStateOf(false) }
    val taps = remember { ArrayList<Long>() }
    fun shift(ms: Double) = deck.regrid(g.shifted(ms / 1000 * deck.sampleRate))
    fun tempo(bpm: Double) {
        if (bpm !in 30.0..300.0) return
        // Hold the beat under the needle while the rest stretches around it.
        val pos = console.frame.position(deck.index)
        val b = round(g.beatAt(pos))
        val fpb = 60.0 * deck.sampleRate / bpm
        deck.regrid(Grid.constant(g.frameAt(b) - b * fpb, fpb))
    }
    Sheet({ if (deck.click) deck.toggleClick(); onClose() }, tr(R.string.beat_grid)) {
        Box(Modifier.padding(horizontal = 12.dp).fillMaxWidth().height(110.dp).clip(Corner).background(Ink.well)) {
            WaveStrip(deck, Stand.Middle, Modifier.fillMaxSize())
            Canvas(Modifier.fillMaxSize()) { playhead() }
        }
        Row(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            IconKey(if (deck.playing) Icons.pause else Icons.play, tr(R.string.play), deck::toggle, Modifier.size(56.dp, 48.dp), deck.playing, Ink.go)
            Key(tr(R.string.click), deck::toggleClick, Modifier.weight(1f).height(48.dp), deck.click, ink)
            Key(tr(R.string.downbeat_here), {
                val b = round(g.beatAt(console.frame.position(deck.index)))
                deck.regrid(g.renumbered(-(b.mod(4.0))))
            }, Modifier.weight(1.6f).height(48.dp))
        }
        Row(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Label(tr(R.string.shift), Modifier.width(64.dp), Type.body, Ink.soft)
            for (ms in doubleArrayOf(-10.0, -1.0, 1.0, 10.0)) Key("${if (ms > 0) "+" else "−"}${abs(ms).toInt()} ms", { shift(ms) }, Modifier.weight(1f).height(48.dp))
        }
        Row(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Label(tr(R.string.bpm_short), Modifier.width(64.dp), Type.body, Ink.soft)
            val bpm = 60.0 * deck.sampleRate / g.framesPerBeat(console.frame.position(deck.index))
            Key("÷2", { deck.regrid(g.scaled(0.5, console.frame.position(deck.index))) }, Modifier.weight(0.8f).height(48.dp), describe = tr(R.string.tempo_half))
            Key("%.2f".format(Locale.US, bpm), { typing = true }, Modifier.weight(1.4f).height(48.dp), describe = tr(R.string.tempo_type))
            Key("×2", { deck.regrid(g.scaled(2.0, console.frame.position(deck.index))) }, Modifier.weight(0.8f).height(48.dp), describe = tr(R.string.tempo_double))
            Key(tr(R.string.tempo_tap_short), {
                val now = System.nanoTime()
                if (taps.isNotEmpty() && now - taps.last() > 2_000_000_000L) taps.clear()
                taps.add(now)
                if (taps.size >= 5) {
                    val beat = (taps.last() - taps.first()) / 1e9 / (taps.size - 1) * (1 + deck.tempo)
                    tempo((60 / beat * 10).roundToInt() / 10.0)
                }
            }, Modifier.weight(1f).height(48.dp), describe = tr(R.string.tempo_tap))
        }
        Label(tr(R.string.grid_help), Modifier.padding(horizontal = 20.dp), Type.small, Ink.faint, lines = 4)
    }
    if (typing) TextSheet(tr(R.string.bpm_short), "", "128.00", { typing = false }) { it.replace(',', '.').toDoubleOrNull()?.let(::tempo) }
}

// --- menu ----------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MenuSheet(nav: Nav) {
    val app = LocalApp.current
    val console = app.console
    val context = LocalContext.current
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) console.output.mic(true) }
    Sheet({ nav.go(Place.Booth) }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            FlowRow(Modifier.weight(1f), Arrangement.spacedBy(14.dp), Arrangement.spacedBy(8.dp)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Knob(console.mixer.master, console.mixer::moveMaster, tr(R.string.master), size = 52.dp, centred = false, from = 0f, reset = 0.8f)
                    Label(tr(R.string.master), Modifier.padding(top = 4.dp), Type.small, Ink.soft)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Knob(console.mixer.samplerGain, console.mixer::turnSampler, tr(R.string.tab_sampler), size = 52.dp, centred = false, from = 0f, reset = 0.8f)
                    Label(tr(R.string.tab_sampler), Modifier.padding(top = 4.dp), Type.small, Ink.soft)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Knob(console.mixer.pianoGain, console.mixer::turnPiano, tr(R.string.tab_piano), size = 52.dp, centred = false, from = 0f, reset = 0.8f)
                    Label(tr(R.string.tab_piano), Modifier.padding(top = 4.dp), Type.small, Ink.soft)
                }
                if (console.hasCueBus) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Knob(console.mixer.phonesGain, console.mixer::turnPhones, tr(R.string.phones), size = 52.dp, centred = false, from = 0f, reset = 0.8f, ink = Ink.warn)
                        Label(tr(R.string.phones), Modifier.padding(top = 4.dp), Type.small, Ink.soft)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Knob(console.mixer.phonesMix, console.mixer::turnPhonesMix, tr(R.string.phones_mix), size = 52.dp, centred = false, from = 0f, ink = Ink.warn)
                        Label(tr(R.string.phones_mix), Modifier.padding(top = 4.dp), Type.small, Ink.soft)
                    }
                }
            }
            Level(Modifier.width(18.dp).height(64.dp))
        }
        Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            val on = console.output.micOn
            IconKey(Icons.mic, tr(R.string.mic), {
                if (on) console.output.mic(false)
                else if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) console.output.mic(true)
                else mic.launch(android.Manifest.permission.RECORD_AUDIO)
            }, Modifier.size(56.dp, 48.dp), on, Ink.red)
            if (on) Slider(console.mixer.micGain, console.mixer::turnMic, tr(R.string.mic_level), Modifier.weight(1f))
            else Label(tr(R.string.mic_detail), Modifier.weight(1f), Type.label, Ink.soft, lines = 2)
        }
        Rule(Modifier.padding(vertical = 4.dp))
        SheetRow(tr(R.string.automix), { nav.go(Place.Automix) }, Icons.mix)
        SheetRow(tr(R.string.recordings), { nav.go(Place.Recordings) }, Icons.record)
        SheetRow(tr(R.string.controllers), { nav.go(Place.Midi) }, Icons.midi, app.midi.devices.joinToString().ifEmpty { null })
        SheetRow(tr(R.string.settings), { nav.go(Place.Settings) }, Icons.gear)
        SheetRow(tr(R.string.help), { nav.go(Place.Help) }, Icons.info)
    }
}

/** Master level, in the room's terms: green, amber near the top, red when the limiter bites. */
@Composable
fun Level(modifier: Modifier = Modifier) {
    val console = LocalApp.current.console
    Canvas(modifier) {
        console.clock.longValue
        val f = console.frame
        val gap = 2.dp.toPx()
        val w = (size.width - gap) / 2
        for (c in 0..1) {
            val v = if (c == 0) f.masterL else f.masterR
            val l = if (v <= 0.008f) 0f else (1 + kotlin.math.log10(v) * 20 / 42).coerceIn(0f, 1f)
            val x = c * (w + gap)
            drawRect(Ink.well, Offset(x, 0f), size.copy(width = w))
            val h = size.height * l
            drawRect(if (f.limiter < 0.89f) Ink.red else if (l > 0.93f) Ink.warn else Ink.go, Offset(x, size.height - h), size.copy(width = w, height = h))
        }
    }
}

// --- pages ---------------------------------------------------------------------------------------

@Composable
fun Page(title: String, nav: Nav, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().background(Ink.lacquer).windowInsetsPadding(WindowInsets.safeDrawing), horizontalAlignment = Alignment.CenterHorizontally,
) {
    Row(Modifier.widthIn(max = 720.dp).fillMaxWidth().height(56.dp).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(Icons.back, tr(R.string.back), { nav.back() }, Modifier.padding(horizontal = 4.dp))
        Label(title, style = Type.title)
    }
    Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().weight(1f), content = content)
}

@Composable
private fun Head(text: String) = Label(text, Modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 4.dp), Type.heading)

@Composable
private fun Toggle(title: String, detail: String?, on: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).padding(start = 20.dp, end = 14.dp, top = 4.dp, bottom = 4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Label(title, style = Type.body, lines = 2)
        if (detail != null) Label(detail, style = Type.small, color = Ink.faint, lines = 3)
    }
    Switch(on, onChange, title)
}

@Composable
private fun <T> Pick(title: String, detail: String?, options: List<T>, chosen: T, onChoose: (T) -> Unit, name: @Composable (T) -> String) = Column(
    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp),
) {
    Column {
        Label(title, style = Type.body, lines = 2)
        if (detail != null) Label(detail, style = Type.small, color = Ink.faint, lines = 4)
    }
    Choices(options, chosen, onChoose, name, Modifier.fillMaxWidth())
}

@Composable
private fun Amount(title: String, value: Float, shown: String, onMove: (Float) -> Unit) = Sized(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) { maxWidth, _ ->
    if (maxWidth < 300.dp) Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Label(title, Modifier.weight(1f), Type.body, lines = 2)
            Label(shown, style = Type.label, color = Ink.soft, align = TextAlign.End)
        }
        Slider(value, onMove, title, Modifier.fillMaxWidth())
    } else Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Label(title, Modifier.width(124.dp), Type.body, lines = 2)
        Slider(value, onMove, title, Modifier.weight(1f))
        Label(shown, Modifier.width(52.dp), Type.label, Ink.soft, align = TextAlign.End)
    }
}

@Composable
fun SettingsPage(nav: Nav) {
    val app = LocalApp.current
    val s = app.settings
    val console = app.console
    Page(tr(R.string.settings), nav) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            Head(tr(R.string.set_decks))
            Toggle(tr(R.string.set_four), tr(R.string.set_four_detail), s.fourDecks) { s.fourDecks = it; if (!it) { console.left = 0; console.right = 1 } }
            Pick(tr(R.string.set_range), null, Settings.TEMPO_RANGES, s.tempoRange, { s.tempoRange = it }) { "±$it" }
            Toggle(tr(R.string.set_autosync), tr(R.string.set_autosync_detail), s.autoSync) { s.autoSync = it; console.decks.forEach { d -> if (d.synced != it) d.toggleSync() } }
            Toggle(tr(R.string.set_bars), tr(R.string.set_bars_detail), s.syncBars) { s.syncBars = it; console.decks.forEach(Deck::ramps) }
            Toggle(tr(R.string.keylock), tr(R.string.set_keylock_detail), s.keylock) { s.keylock = it; console.decks.forEach { d -> if (d.keylock != it) d.toggleKeylock() } }
            Toggle(tr(R.string.quantize), tr(R.string.set_quantize_detail), s.quantize) { s.quantize = it; console.decks.forEach { d -> if (d.quantize != it) d.toggleQuantize() } }
            Toggle(tr(R.string.set_firstbeat), null, s.startAtFirstBeat) { s.startAtFirstBeat = it }
            Toggle(tr(R.string.set_reset_tempo), null, s.resetTempo) { s.resetTempo = it }
            Toggle(tr(R.string.set_bend), tr(R.string.set_bend_detail), s.platterBends) { s.platterBends = it }
            Amount(tr(R.string.set_brake), s.brakeSec / 4, "%.1f s".format(SPANISH, s.brakeSec)) { s.brakeSec = (it * 40).roundToInt() / 10f; console.decks.forEach(Deck::ramps) }
            Amount(tr(R.string.set_start), s.startSec / 2, "%.1f s".format(SPANISH, s.startSec)) { s.startSec = (it * 20).roundToInt() / 10f; console.decks.forEach(Deck::ramps) }

            Head(tr(R.string.set_mixer))
            Pick(tr(R.string.set_curve), null, listOf(0, 1, 2), s.curve, console.mixer::curve) { tr(intArrayOf(R.string.curve_smooth, R.string.curve_open, R.string.curve_cut)[it]) }
            Toggle(tr(R.string.set_reverse), null, s.reverseCrossfader) { s.reverseCrossfader = it; console.mixer.moveCrossfader(console.mixer.crossfader) }
            Toggle(tr(R.string.set_autogain), tr(R.string.set_autogain_detail), s.autoGain) { s.autoGain = it }
            Amount(tr(R.string.set_resonance), s.resonance, "${(s.resonance * 100).roundToInt()} %") { s.resonance = it; console.decks.forEach(Deck::ramps) }
            Amount(tr(R.string.set_duck), s.micDuck, "${(s.micDuck * 100).roundToInt()} %", console.mixer::duck)

            Head(tr(R.string.set_audio))
            val four = remember(console.output.devicesTick) { console.output.hasFourChannels() }
            val dualAvailable = remember(console.output.devicesTick) { console.output.canDualRoute() }
            val modes = remember(four, dualAvailable, s.phonesMode) {
                buildList {
                    add(0); add(1); add(2)
                    if (four) add(3)
                    if (dualAvailable || s.phonesMode == 4) add(4)
                }
            }
            val phonesIndex = s.phonesMode.coerceIn(PHONES.indices)
            Pick(tr(R.string.set_phones), tr(PHONES[phonesIndex].second), modes, phonesIndex, { console.mixer.phonesMode(it); console.output.start() }) { tr(PHONES[it.coerceIn(PHONES.indices)].first) }
            if (s.phonesMode == 4) {
                when (console.output.dualStatus) {
                    Output.DualStatus.Active -> Label(tr(R.string.phones_dual_active), Modifier.padding(horizontal = 20.dp, vertical = 4.dp), Type.small, Ink.soft, lines = 3)
                    Output.DualStatus.Fallback -> Label(tr(R.string.phones_dual_fallback), Modifier.padding(horizontal = 20.dp, vertical = 4.dp), Type.small, Ink.warn, lines = 3)
                    Output.DualStatus.Off -> Unit
                }
            }
            val devices = remember(console.output.devicesTick) { console.output.devices() }
            if (devices.size > 1 && Build.VERSION.SDK_INT >= 23) {
                Head(tr(R.string.set_output))
                SheetRow(tr(R.string.output_auto), { console.output.choose(0) }, trailing = { if (console.output.device == 0) Icon(Icons.check, null, size = 18.dp) })
                for (d in devices) SheetRow(deviceName(d.type, d.productName.toString()), { console.output.choose(d.id) }, trailing = { if (console.output.device == d.id) Icon(Icons.check, null, size = 18.dp) })
                if (s.phonesMode == 4) {
                    Head(tr(R.string.set_cue_output))
                    for (d in devices.filter { console.output.device == 0 || it.id != console.output.device }) {
                        SheetRow(deviceName(d.type, d.productName.toString()), { console.output.chooseCue(d.id) }, trailing = { if (console.output.cueDevice == d.id) Icon(Icons.check, null, size = 18.dp) })
                    }
                }
            }
            Pick(tr(R.string.set_buffer), tr(R.string.set_buffer_detail), listOf(1, 2, 4, 8), s.bursts, { s.bursts = it; console.output.start() }) { tr(when (it) { 1 -> R.string.buffer_min; 2 -> R.string.buffer_normal; 4 -> R.string.buffer_safe; else -> R.string.buffer_max }) }
            var report by remember { mutableStateOf<Output.Report?>(null) }
            LaunchedEffect(Unit) {
                while (true) {
                    report = console.output.report()
                    delay(700)
                }
            }
            report?.let { r ->
                Label(
                    if (!r.running) tr(R.string.audio_stopped)
                    else tr(R.string.audio_report, r.rate / 1000f, r.buffer, r.latencyMs.roundToInt(), tr(if (r.lowLatency) R.string.audio_backend_low_latency else R.string.audio_backend_standard), (console.frame.load * 100).roundToInt(), r.dropouts),
                    Modifier.padding(horizontal = 20.dp, vertical = 6.dp), Type.small, Ink.soft, lines = 3,
                )
            }
            Toggle(tr(R.string.set_share), tr(R.string.set_share_detail), s.shareAudio) { s.shareAudio = it }
            Toggle(tr(R.string.set_unplug), null, s.pauseOnUnplug) { s.pauseOnUnplug = it }
            Pick(tr(R.string.set_record), null, listOf(1, 0), s.recordFormat, { s.recordFormat = it }) { if (it == 1) "M4A (AAC 256)" else "WAV" }

            Head(tr(R.string.set_library))
            val notationIndex = s.keyNotation.coerceIn(0, 2)
            Pick(tr(R.string.set_notation), null, listOf(0, 1, 2), notationIndex, { s.keyNotation = it }) { listOf("8A", "Am", "1m")[it.coerceIn(0, 2)] }
            val bpmIndex = s.bpmRange.coerceIn(Settings.BPM_RANGES.indices)
            Pick(tr(R.string.set_bpm), tr(R.string.set_bpm_detail), listOf(0, 1, 2, 3, 4, 5), bpmIndex, { s.bpmRange = it }) { if (it == 0) tr(R.string.auto) else Settings.BPM_RANGES[it.coerceIn(Settings.BPM_RANGES.indices)].let { (a, b) -> "${a.toInt()}–${b.toInt()}" } }
            Toggle(tr(R.string.set_analyse), if (app.analyses.pending > 0) tr(R.string.analysing, app.analyses.pending) else tr(R.string.set_analyse_detail), s.autoAnalyse) { s.autoAnalyse = it; if (it) app.analyses.resume() else app.analyses.pause() }
            val scope = rememberCoroutineScope()
            SheetRow(tr(R.string.set_reanalyse), { scope.launch { app.db.tracks().forgetAnalysis() } }, Icons.loop, tr(R.string.set_reanalyse_detail))
            SheetRow(tr(R.string.set_rescan), { scope.launch { app.library.scan() } }, Icons.search, if (app.library.scanning) tr(R.string.scanning) else null)

            Head(tr(R.string.set_screen))
            val orientationIndex = s.orientation.coerceIn(0, 2)
            Pick(tr(R.string.set_orientation), null, listOf(0, 1, 2), orientationIndex, { s.orientation = it }) { tr(intArrayOf(R.string.auto, R.string.landscape, R.string.portrait)[it.coerceIn(0, 2)]) }
            Toggle(tr(R.string.set_remaining), null, s.remaining) { s.remaining = it }
            Toggle(tr(R.string.set_haptics), null, s.haptics) { s.haptics = it }
            Toggle(tr(R.string.set_awake), null, s.keepAwake) { s.keepAwake = it }
            Label("Rille ${BuildConfig.VERSION_NAME}", Modifier.padding(20.dp), Type.small, Ink.faint)
        }
    }
}

private val PHONES = listOf(
    R.string.phones_off to R.string.phones_off_detail, R.string.phones_left to R.string.phones_split_detail, R.string.phones_right to R.string.phones_split_detail, R.string.phones_pair to R.string.phones_pair_detail, R.string.phones_dual to R.string.phones_dual_detail,
)

@Composable
private fun deviceName(type: Int, product: String): String = when (type) {
    2 -> tr(R.string.out_speaker)
    3, 4 -> tr(R.string.out_jack)
    8, 26, 27 -> "Bluetooth · $product"
    11, 12, 22 -> "USB · $product"
    9 -> "HDMI · $product"
    else -> product
}

// --- automix -------------------------------------------------------------------------------------

@Composable
fun AutomixSheet(nav: Nav) {
    val app = LocalApp.current
    val mix = app.console.automix
    val s = app.settings
    val styleIndex = s.mixStyle.coerceIn(0, 3)
    val mixing by remember(mix) { derivedStateOf { mix.progress >= 0f && !mix.auto } }
    Sheet({ nav.go(Place.Booth) }, tr(R.string.automix)) {
        Label(tr(R.string.automix_detail), Modifier.padding(horizontal = 20.dp), Type.body, Ink.soft, lines = 5)
        Pick(tr(R.string.mix_style), tr(intArrayOf(R.string.style_blend_detail, R.string.style_filter_detail, R.string.style_echo_detail, R.string.style_cut_detail)[styleIndex]), listOf(0, 1, 2, 3), styleIndex, { s.mixStyle = it }) {
            tr(intArrayOf(R.string.style_blend, R.string.filter, R.string.fx_echo, R.string.style_cut)[it.coerceIn(0, 3)])
        }
        Pick(tr(R.string.mix_length), null, listOf(8, 16, 32, 64), s.mixBeats, { s.mixBeats = it }) { tr(R.string.n_beats, it) }
        Toggle(tr(R.string.automix_keep), tr(R.string.automix_keep_detail), mix.keepGoing) { mix.keepGoing = it }
        Row(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), Arrangement.spacedBy(8.dp)) {
            TextButton(tr(if (mixing) R.string.mix_cancel else R.string.mix_now), { mix.mixNow(); nav.go(Place.Booth) }, Modifier.weight(1f), glyph = Icons.mix)
            TextButton(tr(if (mix.auto) R.string.automix_stop else R.string.automix_start), { mix.toggleAuto(); nav.go(Place.Booth) }, Modifier.weight(1f), primary = true)
        }
        SheetRow(tr(R.string.see_queue), { nav.go(Place.Library); nav.show(Shelf.Queue) }, Icons.queue, queueNote(mix.queue))
    }
}

// --- recordings ----------------------------------------------------------------------------------

@Composable
fun RecordingsPage(nav: Nav) {
    val app = LocalApp.current
    val tape = app.console.recorder
    val all by remember { app.db.recordings().all() }.collectAsState(null)
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, SPANISH) }
    var open by remember { mutableStateOf<Recording?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    fun send(action: String, r: Recording) {
        val uri = tape.shareable(r)
        val i = Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (action == Intent.ACTION_SEND) i.setType("audio/*").putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_TEXT, lines(r).joinToString("\n") { "${it.first}  ${it.second}" })
        else i.setDataAndType(uri, "audio/*")
        runCatching { context.startActivity(Intent.createChooser(i, null)) }
    }
    Page(tr(R.string.recordings), nav) {
        val rows = all ?: return@Page
        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            TextButton(if (tape.rolling) tr(R.string.record_stop) + "  " + clockText(tape.seconds) else tr(R.string.record), tape::toggle, glyph = if (tape.rolling) Icons.stop else Icons.record, danger = tape.rolling)
            if (tape.failed) Label(tr(R.string.record_failed), Modifier.weight(1f), Type.small, Ink.warn, lines = 3)
        }
        if (rows.isEmpty()) Empty(tr(R.string.recordings_empty_title), tr(R.string.recordings_empty_detail))
        else LazyColumn(Modifier.weight(1f)) {
            items(rows, key = { it.id }) { r ->
                SheetRow(date.format(Date(r.startedAt)), { open = r }, Icons.wave, clockText((r.durationMs / 1000).toInt()) + " · " + "%.1f MB".format(SPANISH, r.size / 1e6) + " · " + tr(R.string.track_count, lines(r).size))
            }
        }
    }
    open?.let { r ->
        Sheet({ open = null }, date.format(Date(r.startedAt))) {
            for ((time, name) in lines(r)) Row(Modifier.padding(horizontal = 20.dp, vertical = 5.dp), Arrangement.spacedBy(14.dp)) {
                Label(time, Modifier.width(52.dp), Type.label, Ink.soft)
                Label(name, style = Type.body, lines = 2)
            }
            Rule(Modifier.padding(vertical = 8.dp))
            SheetRow(tr(R.string.play), { send(Intent.ACTION_VIEW, r) }, Icons.play)
            SheetRow(tr(R.string.share), { send(Intent.ACTION_SEND, r) }, Icons.share, tr(R.string.share_detail))
            SheetRow(tr(R.string.delete_recording), { open = null; scope.launch { tape.delete(r) } }, Icons.trash, danger = true)
        }
    }
}

private fun lines(r: Recording): List<Pair<String, String>> = r.tracklist.split('\n').mapNotNull { l ->
    val p = l.split('\t')
    val ms = p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
    if (p.size < 3) null else clockText((ms / 1000).toInt()) to (if (p[2].isEmpty()) p[1] else "${p[2]} – ${p[1]}")
}

// --- controllers ---------------------------------------------------------------------------------

@Composable
fun MidiPage(nav: Nav) {
    val hub = LocalApp.current.midi
    var deck by remember { mutableIntStateOf(0) }
    DisposableEffect(hub) { onDispose { hub.learning = null } }
    Page(tr(R.string.controllers), nav) {
        Label(
            if (Build.VERSION.SDK_INT < 23) tr(R.string.midi_old) else if (hub.devices.isEmpty()) tr(R.string.midi_none) else tr(R.string.midi_found, hub.devices.joinToString()),
            Modifier.padding(horizontal = 20.dp), Type.body, Ink.soft, lines = 6,
        )
        val waiting = hub.learning
        if (waiting != null) Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp).clip(Corner).background(Ink.panel).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Label(tr(R.string.midi_waiting, actName(waiting.act)), Modifier.weight(1f), Type.strong, Ink.warn, lines = 3)
            TextButton(tr(R.string.cancel), { hub.learning = null })
        }
        Choices(listOf(0, 1, 2, 3, 4), deck, { deck = it }, { if (it < 4) "ABCD"[it].toString() else tr(R.string.midi_shared) }, Modifier.padding(horizontal = 20.dp, vertical = 10.dp).fillMaxWidth())
        LazyColumn(Modifier.weight(1f)) {
            items(Act.entries.filter { it.perDeck == (deck < 4) }, key = { it.name }) { act ->
                val t = Target(act, if (deck < 4) deck else 0)
                val code = hub.bindings[t]
                SheetRow(actName(act), { hub.learning = t }, detail = code?.let(hub::describe), trailing = { if (code != null) IconButton(Icons.close, tr(R.string.midi_forget), { hub.forget(t) }, tint = Ink.soft, size = 16.dp) })
            }
            item { if (hub.bindings.isNotEmpty()) Row(Modifier.padding(20.dp)) { TextButton(tr(R.string.midi_forget_all), { hub.forgetAll() }, danger = true, confirm = true) } }
        }
    }
}

@Composable
private fun actName(a: Act): String = when (a) {
    Act.Play -> tr(R.string.play)
    Act.Cue -> tr(R.string.cue_short)
    Act.Sync -> tr(R.string.sync_short)
    Act.Fader -> tr(R.string.volume)
    Act.Tempo -> tr(R.string.tempo_label)
    Act.Trim -> tr(R.string.trim)
    Act.High -> tr(R.string.eq_high)
    Act.Mid -> tr(R.string.eq_mid)
    Act.Low -> tr(R.string.eq_low)
    Act.Filter -> tr(R.string.filter)
    Act.Phones -> tr(R.string.phones)
    Act.Jog -> tr(R.string.act_jog)
    Act.JogTouch -> tr(R.string.act_jog_touch)
    Act.Loop4 -> tr(R.string.loop_of, "4")
    Act.LoopHalf -> tr(R.string.loop_half)
    Act.LoopDouble -> tr(R.string.loop_double)
    Act.LoopToggle -> tr(R.string.loop_toggle)
    Act.Keylock -> tr(R.string.keylock)
    Act.Load -> tr(R.string.load_track)
    Act.Crossfader -> tr(R.string.crossfader)
    Act.Master -> tr(R.string.master)
    Act.PhonesMix -> tr(R.string.phones_mix)
    Act.PhonesGain -> tr(R.string.phones)
    Act.Browse -> tr(R.string.act_browse)
    Act.MixNow -> tr(R.string.mix_now)
    Act.Record -> tr(R.string.record)
    Act.Fx1, Act.Fx2 -> tr(R.string.fx_title, if (a == Act.Fx1) 1 else 2)
    Act.Fx1Amount, Act.Fx2Amount -> tr(R.string.act_fx_amount, if (a == Act.Fx1Amount) 1 else 2)
    Act.Fx1Wet, Act.Fx2Wet -> tr(R.string.act_fx_wet, if (a == Act.Fx1Wet) 1 else 2)
    in Act.Cue1..Act.Cue8 -> tr(R.string.cue_n, a.ordinal - Act.Cue1.ordinal + 1)
    else -> tr(R.string.act_pad, a.ordinal - Act.Pad1.ordinal + 1)
}

// --- help and welcome ----------------------------------------------------------------------------

@Composable
fun HelpPage(nav: Nav) = Page(tr(R.string.help), nav) {
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp), Arrangement.spacedBy(18.dp)) {
        for ((title, text) in listOf(
            R.string.help_groove to R.string.help_groove_text, R.string.help_sync to R.string.help_sync_text, R.string.help_waves to R.string.help_waves_text, R.string.help_cues to R.string.help_cues_text,
            R.string.help_fx to R.string.help_fx_text, R.string.help_phones to R.string.help_phones_text, R.string.help_keys to R.string.help_keys_text,
        )) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Label(tr(title), style = Type.heading, lines = 2)
            Label(tr(text), style = Type.body, color = Ink.soft, lines = 20)
        }
        Label(tr(R.string.credits), style = Type.small, color = Ink.faint, lines = 12)
    }
}

@Composable
fun Welcome(nav: Nav) {
    val app = LocalApp.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        app.library.permissionChanged()
        app.settings.welcomed = true
        nav.go(Place.Booth)
    }
    Sheet({ app.settings.welcomed = true; nav.go(Place.Booth) }) {
        Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp), Arrangement.spacedBy(12.dp)) {
            Image(painterResource(R.drawable.logo), null, Modifier.size(52.dp))
            Label(tr(R.string.welcome_title), style = Type.title, lines = 3)
            Label(tr(R.string.welcome_text), style = Type.body, color = Ink.soft, lines = 8)
            TextButton(tr(R.string.access_give), {
                ask.launch(listOfNotNull(app.library.permission(), if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.POST_NOTIFICATIONS else null, if (Build.VERSION.SDK_INT <= 28) android.Manifest.permission.WRITE_EXTERNAL_STORAGE else null).toTypedArray())
            }, Modifier.fillMaxWidth(), primary = true)
            TextButton(tr(R.string.welcome_demo), { app.settings.welcomed = true; nav.go(Place.Booth) }, Modifier.fillMaxWidth())
        }
    }
}
