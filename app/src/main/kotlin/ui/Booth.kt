package app.rille.dj.ui

import android.graphics.Paint
import android.os.Build
import android.view.RoundedCorner
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.rille.dj.R
import app.rille.dj.audio.AutoMix
import app.rille.dj.audio.Deck
import app.rille.dj.audio.Fault
import app.rille.dj.audio.Stage
import app.rille.dj.data.Key as MusicKey
import app.rille.dj.data.rememberArt
import kotlin.math.floor

private val Gap = 6.dp
private val Edge = 6.dp

/** The smallest windows the two shapes are drawn for. In anything smaller the console shrinks as a whole, so no control goes missing. */
private val WideLeast = DpSize(560.dp, 316.dp)
private val TallLeast = DpSize(320.dp, 500.dp)

/** The console. Same parts, arranged for the shape at hand: phone or tablet, upright or on its side, folded out, or half a screen. */
@Composable
fun Booth(nav: Nav) = Sized(
    Modifier.fillMaxSize().background(Ink.lacquer).windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).union(WindowInsets.ime)).roundCorners(),
) { width, height ->
    val side = width > height * 1.05f
    val least = if (side) WideLeast else TallLeast
    val scale = minOf(1f, width / least.width, height / least.height).coerceAtLeast(0.72f)
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(d.density * scale, d.fontScale.coerceAtMost(1.15f))) {
        val w = width / scale
        val h = height / scale
        when {
            side && w >= 1000.dp && h >= 700.dp -> Desk(nav, w, h)
            side && h >= 620.dp -> Shelved(nav, h * 0.6f) { Wide(nav, w, it) }
            side -> Wide(nav, w, h)
            w >= 600.dp && h >= 1100.dp -> Shelved(nav, h * 0.66f) { Tall(nav, w, it) }
            else -> Tall(nav, w, h)
        }
    }
}

/** Keeps the outermost keys clear of a rounded panel. Android tells the radius from version 12 on. */
@Composable
private fun Modifier.roundCorners(): Modifier {
    if (Build.VERSION.SDK_INT < 31) return this
    val insets = LocalView.current.rootWindowInsets ?: return this
    val r = with(LocalDensity.current) {
        maxOf(
            insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0,
            insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0,
            insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0,
            insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0,
        ).toDp()
    }
    return if (r > 0.dp) padding(horizontal = r * 0.1f, vertical = r * 0.1f) else this
}

// --- arrangements --------------------------------------------------------------------------------

/** Console above, library below. */
@Composable
private fun Shelved(nav: Nav, top: Dp, console: @Composable (Dp) -> Unit) = Column(Modifier.fillMaxSize()) {
    Box(Modifier.height(top)) { console(top) }
    Rule(Modifier.padding(top = 4.dp))
    LibraryPane(nav, Modifier.weight(1f).fillMaxWidth(), docked = true)
}

@Composable
private fun Overviews(a: Deck, b: Deck, height: Dp) = Row(Modifier.height(height), Arrangement.spacedBy(Gap)) {
    Overview(a, Modifier.weight(1f).fillMaxHeight().clip(Corner))
    Overview(b, Modifier.weight(1f).fillMaxHeight().clip(Corner))
}

@Composable
private fun Tall(nav: Nav, w: Dp, h: Dp) {
    val console = LocalApp.current.console
    val (a, b) = console.shown()
    val half = (w - Edge * 2 - Gap) / 2
    val head = if (half >= 250.dp || h < 560.dp) 48.dp else 66.dp
    val strip = if (h < 540.dp) 0.dp else if (h < 760.dp) 24.dp else 34.dp
    val rest = h - 8.dp - 48.dp - head - strip - 40.dp - 56.dp - 48.dp - Gap * (if (strip > 0.dp) 8 else 7)
    // From this width on both channels fit between the platters and stay in sight.
    val between = w >= 640.dp
    var panel = (rest * (if (between) 0.32f else 0.38f)).coerceIn(104.dp, 232.dp)
    var waves = (rest * 0.24f).coerceIn(44.dp, 150.dp)
    val disc = minOf(rest - panel - waves, if (between) (w - 344.dp) / 2 else w / 2 - 56.dp)
    val platters = disc >= 92.dp
    if (platters) {
        // Whatever the platters cannot use goes to the parts that can.
        val spare = rest - panel - waves - disc
        waves += spare * 0.4f
        panel += spare * 0.6f
    } else {
        waves = (rest + Gap) * 0.38f
        panel = rest + Gap - waves
    }
    val tabs = Tab.entries.filter { if (it == Tab.Decks) !platters else it != Tab.Mix || !platters || !between }
    Column(Modifier.fillMaxWidth().height(h).padding(horizontal = Edge, vertical = 4.dp), Arrangement.spacedBy(Gap)) {
        TopBar(nav, Modifier.height(48.dp), w)
        Row(Modifier.height(head), Arrangement.spacedBy(Gap)) {
            DeckHeader(a, nav, half, head)
            DeckHeader(b, nav, half, head)
        }
        if (strip > 0.dp) Overviews(a, b, strip)
        WavePair(a, b, Modifier.height(waves))
        if (platters) Row(Modifier.height(disc).fillMaxWidth(), if (between) Arrangement.spacedBy(Gap) else Arrangement.SpaceBetween) {
            TempoColumn(a, Modifier.width(38.dp).fillMaxHeight())
            Platter(a, Modifier.size(disc)) { nav.browse(a) }
            if (between) {
                Channel(a, false, Modifier.weight(1f).fillMaxHeight().padding(start = Gap))
                Channel(b, true, Modifier.weight(1f).fillMaxHeight().padding(end = Gap))
            }
            Platter(b, Modifier.size(disc)) { nav.browse(b) }
            TempoColumn(b, Modifier.width(38.dp).fillMaxHeight())
        }
        TabBar(nav, tabs, w - Edge * 2, Modifier.height(40.dp))
        PanelPair(nav, tabs, a, b, Modifier.height(panel))
        Row(Modifier.height(56.dp), Arrangement.spacedBy(Gap * 2)) {
            Transport(a, false, Modifier.weight(1f).fillMaxHeight())
            Transport(b, true, Modifier.weight(1f).fillMaxHeight())
        }
        Cross(Modifier.fillMaxWidth().height(48.dp))
    }
}

@Composable
private fun Wide(nav: Nav, w: Dp, h: Dp) {
    val console = LocalApp.current.console
    val (a, b) = console.shown()
    val bar = if (w >= 760.dp) 324.dp else if (w >= 640.dp) 268.dp else 232.dp
    val half = (w - Edge * 2 - bar - Gap * 2) / 2
    val strip = if (h >= 340.dp) 18.dp else 0.dp
    var waves = ((h - 52.dp - strip) * 0.27f).coerceIn(52.dp, 150.dp)
    val rest = h - 8.dp - 44.dp - strip - waves - Gap * (if (strip > 0.dp) 3 else 2)
    val keys = if (rest >= 200.dp) 52.dp else 46.dp
    val tempo = 40.dp
    // The middle keeps room for two channels; the platters take what is left.
    val middle = 240.dp
    val disc = minOf(rest - keys - Gap, (w - Edge * 2 - Gap * 3 - (tempo + Gap) * 2 - middle) / 2, w * 0.28f).coerceAtLeast(60.dp)
    waves += (rest - keys - Gap - disc).coerceAtLeast(0.dp) * 0.7f
    val tabs = Tab.entries - Tab.Decks
    Column(Modifier.fillMaxWidth().height(h).padding(horizontal = Edge, vertical = 4.dp), Arrangement.spacedBy(Gap)) {
        Row(Modifier.height(44.dp), Arrangement.spacedBy(Gap), Alignment.CenterVertically) {
            DeckHeader(a, nav, half, 44.dp)
            TopBar(nav, Modifier.width(bar).fillMaxHeight(), bar)
            DeckHeader(b, nav, half, 44.dp)
        }
        if (strip > 0.dp) Overviews(a, b, strip)
        WavePair(a, b, Modifier.height(waves))
        Row(Modifier.weight(1f), Arrangement.spacedBy(Gap * 1.5f)) {
            Column(Modifier.width(disc + tempo + Gap), Arrangement.spacedBy(Gap)) {
                Row(Modifier.weight(1f), Arrangement.spacedBy(Gap), Alignment.CenterVertically) {
                    TempoColumn(a, Modifier.width(tempo).fillMaxHeight())
                    Platter(a, Modifier.size(disc)) { nav.browse(a) }
                }
                Transport(a, false, Modifier.fillMaxWidth().height(keys))
            }
            Column(Modifier.weight(1f), Arrangement.spacedBy(Gap)) {
                TabBar(nav, tabs, w - Edge * 2 - Gap * 3 - (disc + tempo + Gap) * 2, Modifier.height(36.dp))
                PanelPair(nav, tabs, a, b, Modifier.weight(1f))
                Cross(Modifier.fillMaxWidth().height(keys - 4.dp))
            }
            Column(Modifier.width(disc + tempo + Gap), Arrangement.spacedBy(Gap)) {
                Row(Modifier.weight(1f), Arrangement.spacedBy(Gap), Alignment.CenterVertically) {
                    Platter(b, Modifier.size(disc)) { nav.browse(b) }
                    TempoColumn(b, Modifier.width(tempo).fillMaxHeight())
                }
                Transport(b, true, Modifier.fillMaxWidth().height(keys))
            }
        }
    }
}

private enum class Dock(val title: Int, val glyph: Glyph) { Library(R.string.library, Icons.library), Fx(R.string.tab_fx, Icons.echo), Sampler(R.string.tab_sampler, Icons.pads), Piano(R.string.tab_piano, Icons.piano) }

@Composable
private fun Desk(nav: Nav, w: Dp, h: Dp) {
    val console = LocalApp.current.console
    val (a, b) = console.shown()
    var dock by rememberSaveable { mutableStateOf<Dock?>(Dock.Library) }
    val bar = 296.dp
    val half = (w - 20.dp - bar - Gap * 2) / 2
    val shelf = when (dock) {
        null -> 0.dp
        Dock.Library -> (h * 0.28f).coerceIn(188.dp, 440.dp)
        else -> (h * 0.26f).coerceIn(176.dp, 280.dp)
    }
    val fixed = 8.dp + 56.dp + 22.dp + 44.dp + shelf + Gap * (if (dock == null) 4 else 5)
    var waves = (h * 0.14f).coerceIn(84.dp, 180.dp)
    val main = h - fixed - waves
    val keys = if (main >= 280.dp) 60.dp else 52.dp
    val mixer = (w * 0.26f).coerceIn(270.dp, 380.dp)
    val side = (w - 20.dp - mixer - Gap * 4) / 2
    val disc = minOf(main - keys - Gap, side - 48.dp - Gap * 2.5f - 126.dp).coerceAtLeast(80.dp)
    waves += (main - keys - Gap - disc).coerceAtLeast(0.dp) * 0.6f
    Column(Modifier.fillMaxWidth().height(h).padding(horizontal = 10.dp, vertical = 4.dp), Arrangement.spacedBy(Gap)) {
        Row(Modifier.height(56.dp), Arrangement.spacedBy(Gap), Alignment.CenterVertically) {
            DeckHeader(a, nav, half, 56.dp)
            TopBar(nav, Modifier.width(bar).fillMaxHeight(), bar)
            DeckHeader(b, nav, half, 56.dp)
        }
        Overviews(a, b, 22.dp)
        WavePair(a, b, Modifier.height(waves))
        Row(Modifier.weight(1f), Arrangement.spacedBy(Gap * 2)) {
            DeskDeck(a, false, disc, keys, nav, Modifier.weight(1f).fillMaxHeight())
            Column(Modifier.width(mixer).fillMaxHeight(), Arrangement.spacedBy(Gap)) {
                Row(Modifier.weight(1f), Arrangement.spacedBy(Gap * 2)) {
                    Channel(a, false, Modifier.weight(1f).fillMaxHeight())
                    Channel(b, true, Modifier.weight(1f).fillMaxHeight())
                }
                Cross(Modifier.fillMaxWidth().height(keys - 6.dp))
            }
            DeskDeck(b, true, disc, keys, nav, Modifier.weight(1f).fillMaxHeight())
        }
        Row(Modifier.height(44.dp), Arrangement.spacedBy(Gap), Alignment.CenterVertically) {
            for (d in Dock.entries) {
                val name = tr(d.title)
                Key(name, { dock = if (dock == d) null else d }, Modifier.width(if (w >= 1160.dp) 136.dp else 104.dp).fillMaxHeight(), dock == d) { ink ->
                    Row(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                        Icon(d.glyph, null, tint = ink, size = 18.dp)
                        Snug(name, style = Type.strong, color = ink)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            MasterKnobs(console)
            Spacer(Modifier.width(Gap))
            IconKey(Icons.edit, tr(R.string.edit_pads), { nav.editing = !nav.editing }, Modifier.width(48.dp).fillMaxHeight(), nav.editing, size = 18.dp)
        }
        when (dock) {
            Dock.Library -> LibraryPane(nav, Modifier.height(shelf).fillMaxWidth(), docked = true)
            Dock.Fx -> Row(Modifier.height(shelf).padding(bottom = 6.dp), Arrangement.spacedBy(Gap * 2)) {
                for (e in console.effects) FxPanel(e, Modifier.weight(1f).fillMaxHeight())
            }
            Dock.Sampler -> SamplerPanel(console.sampler, nav.editing, Modifier.height(shelf).fillMaxWidth().padding(bottom = 6.dp))
            Dock.Piano -> PianoPanel(console.piano, Modifier.height(shelf).fillMaxWidth().padding(bottom = 6.dp))
            null -> Unit
        }
    }
}

@Composable
private fun DeskDeck(deck: Deck, mirrored: Boolean, disc: Dp, keys: Dp, nav: Nav, modifier: Modifier) {
    var loops by rememberSaveable { mutableStateOf(false) }
    val parts = listOf<@Composable () -> Unit>(
        { TempoColumn(deck, Modifier.width(48.dp).fillMaxHeight()) },
        { Platter(deck, Modifier.size(disc)) { nav.browse(deck) } },
    )
    val pads = @Composable { m: Modifier ->
        Column(m, Arrangement.spacedBy(4.dp)) {
            Choices(listOf(false, true), loops, { loops = it }, { tr(if (it) R.string.tab_loops else R.string.tab_cues) }, Modifier.fillMaxWidth(), height = 40.dp)
            if (loops) LoopsPanel(deck, Modifier.weight(1f).fillMaxWidth()) else CuesPanel(deck, nav.editing, Modifier.weight(1f).fillMaxWidth())
        }
    }
    Row(modifier, Arrangement.spacedBy(Gap * 1.5f)) {
        if (mirrored) pads(Modifier.weight(1f).fillMaxHeight())
        Column(Modifier.width(disc + 48.dp + Gap), Arrangement.spacedBy(Gap)) {
            Row(Modifier.weight(1f), Arrangement.spacedBy(Gap), Alignment.CenterVertically) { (if (mirrored) parts.reversed() else parts).forEach { it() } }
            Transport(deck, mirrored, Modifier.fillMaxWidth().height(keys))
        }
        if (!mirrored) pads(Modifier.weight(1f).fillMaxHeight())
    }
}

// --- shared parts --------------------------------------------------------------------------------

@Composable
private fun WavePair(a: Deck, b: Deck, modifier: Modifier) = Column(
    modifier.fillMaxWidth().clip(Corner).background(Ink.well).drawWithContent {
        drawContent()
        playhead()
    },
) {
    WaveStrip(a, Stand.Bottom, Modifier.weight(1f).fillMaxWidth())
    Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.line))
    WaveStrip(b, Stand.Top, Modifier.weight(1f).fillMaxWidth())
}

@Composable
private fun PanelPair(nav: Nav, tabs: List<Tab>, a: Deck, b: Deck, modifier: Modifier) {
    val console = LocalApp.current.console
    val tab = if (nav.tab in tabs) nav.tab else tabs[0]
    val editing = nav.editing
    if (tab == Tab.Sampler) {
        SamplerPanel(console.sampler, editing, modifier.fillMaxWidth())
        return
    }
    if (tab == Tab.Piano) {
        PianoPanel(console.piano, modifier.fillMaxWidth())
        return
    }
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(Gap * 2)) {
        val half = Modifier.weight(1f).fillMaxHeight()
        when (tab) {
            Tab.Decks -> {
                Row(half, Arrangement.spacedBy(Gap)) {
                    TempoColumn(a, Modifier.width(36.dp).fillMaxHeight())
                    Platter(a, Modifier.weight(1f).fillMaxHeight()) { nav.browse(a) }
                }
                Row(half, Arrangement.spacedBy(Gap)) {
                    Platter(b, Modifier.weight(1f).fillMaxHeight()) { nav.browse(b) }
                    TempoColumn(b, Modifier.width(36.dp).fillMaxHeight())
                }
            }
            Tab.Mix -> {
                Channel(a, false, half)
                Channel(b, true, half)
            }
            Tab.Cues -> {
                CuesPanel(a, editing, half)
                CuesPanel(b, editing, half)
            }
            Tab.Loops -> {
                LoopsPanel(a, half)
                LoopsPanel(b, half)
            }
            else -> for (e in console.effects) FxPanel(e, half)
        }
    }
}

/** Words where they fit, symbols where they do not. The pencil keeps its place so the tabs never move under the finger. */
@Composable
private fun TabBar(nav: Nav, tabs: List<Tab>, width: Dp, modifier: Modifier) = Row(modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp)) {
    val now = if (nav.tab in tabs) nav.tab else tabs[0]
    val words = (width - 44.dp) / tabs.size >= 49.dp
    Row(Modifier.weight(1f).fillMaxHeight()) {
        for (t in tabs) {
            val on = t == now
            val name = tr(t.title)
            Box(
                Modifier.weight(1f).fillMaxHeight().clip(Corner)
                    .clickable(remember { MutableInteractionSource() }, PressTint, onClickLabel = name, role = Role.Tab) { nav.tab = t; nav.editing = false }
                    .semantics { selected = on },
                Alignment.Center,
            ) {
                if (words) Snug(name, Modifier.padding(horizontal = 1.dp), Type.label, if (on) Ink.text else Ink.faint)
                else Icon(t.glyph, name, tint = if (on) Ink.text else Ink.faint, size = 20.dp)
                if (on) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth(0.72f).height(2.dp).background(Ink.text))
            }
        }
    }
    IconKey(
        Icons.edit, tr(R.string.edit_pads), { nav.editing = !nav.editing }, Modifier.width(40.dp).fillMaxHeight(), nav.editing,
        enabled = now == Tab.Cues || now == Tab.Sampler, size = 16.dp, base = Ink.panel,
    )
}

@Composable
private fun Cross(modifier: Modifier) {
    val console = LocalApp.current.console
    Crossfader(console.mixer.crossfader, console.mixer::moveCrossfader, tr(R.string.crossfader), DECKS[console.left].main, DECKS[console.right].main, modifier)
}

@Composable
private fun TopBar(nav: Nav, modifier: Modifier, w: Dp) {
    val console = LocalApp.current.console
    val tape = console.recorder
    val mix = console.automix
    val compact = w < 260.dp
    val btnW = if (compact) 38.dp else 44.dp
    Row(modifier, Arrangement.spacedBy(if (compact) 2.dp else 4.dp), Alignment.CenterVertically) {
        if (w >= 340.dp) TextButton(tr(R.string.library), { nav.go(Place.Library) }, glyph = Icons.library)
        else IconButton(Icons.library, tr(R.string.library), { nav.go(Place.Library) }, Modifier.width(btnW))
        Box(Modifier.weight(1f).fillMaxHeight(), Alignment.Center) {
            if (tape.rolling) Box(
                Modifier.clip(Corner)
                    .clickable(remember { MutableInteractionSource() }, PressTint, role = Role.Button, onClickLabel = tr(R.string.recordings)) { nav.go(Place.Recordings) }
                    .padding(horizontal = 4.dp, vertical = 8.dp),
            ) {
                Snug(clockText(tape.seconds), style = Type.heading, color = Ink.red)
            } else if (mix.auto && w >= 240.dp) MixStatus(mix) { nav.go(Place.Library); nav.show(Shelf.Queue) }
            else if (w >= 230.dp) BeatLamps(console.decks[console.left], console.decks[console.right], Modifier.width(if (compact) 52.dp else 64.dp).height(20.dp))
        }
        IconKey(Icons.record, tr(if (tape.rolling) R.string.record_stop else R.string.record), tape::toggle, Modifier.size(btnW, 40.dp), tape.rolling, Ink.red, size = 20.dp, base = Ink.lacquer)
        MixKey(mix, nav)
        IconButton(Icons.more, tr(R.string.menu), { nav.go(Place.Menu) }, Modifier.width(if (compact) 36.dp else 40.dp))
    }
}

/** What automix is about to do, while it runs on its own. */
@Composable
private fun MixStatus(mix: AutoMix, onClick: () -> Unit) {
    val mixing by remember(mix) { derivedStateOf { mix.progress > 0f } }
    val left = mix.countdown
    val next = mix.incoming?.track ?: mix.queue.firstOrNull()
    Column(
        Modifier.fillMaxSize().clip(Corner).clickable(remember { MutableInteractionSource() }, PressTint, onClickLabel = tr(R.string.see_queue), onClick = onClick).padding(horizontal = 6.dp),
        Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        Label(if (mixing) tr(R.string.automix_mixing) else if (left >= 0) tr(R.string.automix_left, clockText(left)) else tr(R.string.automix), style = Type.label, align = TextAlign.Center)
        if (next != null) Label(next.title, style = Type.tiny, color = Ink.soft, align = TextAlign.Center)
    }
}

/** One tap blends into the other deck; the rim fills while it does. */
@Composable
private fun MixKey(mix: AutoMix, nav: Nav) {
    val busy by remember(mix) { derivedStateOf { mix.progress >= 0f } }
    Key(tr(R.string.mix_now), mix::mixNow, Modifier.size(48.dp, 40.dp), mix.auto || busy, Ink.text, onHold = { nav.go(Place.Automix) }, base = Ink.lacquer) { ink ->
        Icon(Icons.mix, null, tint = ink)
        if (busy) Canvas(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp)) { drawRect(Ink.go, size = Size(size.width * mix.progress.coerceAtLeast(0f), size.height)) }
    }
}

/** Beat of the bar on both decks. In sync, the two rows step together. */
@Composable
private fun BeatLamps(a: Deck, b: Deck, modifier: Modifier) {
    val console = LocalApp.current.console
    if (console.playing) Canvas(modifier) {
        val now = console.clock.longValue
        val gap = 3.dp.toPx()
        val w = (size.width - gap * 3) / 4
        val h = (size.height - gap) / 2
        for (row in 0..1) {
            val d = if (row == 0) a else b
            val g = d.grid
            val beat = if (g != null && d.playing) floor(g.beatAt(console.frame.heard(d.index, now))).toLong().mod(4) else -1
            for (i in 0..3) drawRect(if (i == beat) DECKS[d.index].main else Ink.raised, Offset(i * (w + gap), row * (h + gap)), Size(w, h))
        }
    }
}

fun clockText(s: Int): String = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)

/** Track, tempo, key and time left. Three lines when tall, two columns when wide, two lines when it is neither. */
@Composable
private fun DeckHeader(deck: Deck, nav: Nav, width: Dp, height: Dp) {
    val app = LocalApp.current
    val t = deck.track
    val open = { if (t == null) nav.browse(deck) else nav.open(deck) }
    Row(
        Modifier
            .size(width, height)
            .clip(Corner)
            .background(Ink.panel)
            .clickable(remember { MutableInteractionSource() }, PressTint, onClickLabel = tr(if (t == null) R.string.load_track else R.string.deck_options), onClick = open)
            .padding(end = 8.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) {
        LetterTag(deck)
        if (width >= 330.dp && t != null) {
            val cover by rememberArt(app.artwork, t, 128)
            cover?.let { Image(it, null, Modifier.size(height - 10.dp).clip(Corner), contentScale = ContentScale.Crop) }
        }
        if (t == null) {
            Column(Modifier.weight(1f)) {
                Label(tr(R.string.deck_empty), style = Type.strong, color = Ink.soft)
                Label(tr(R.string.load_track), style = Type.small, color = Ink.faint)
            }
            return@Row
        }
        val note = when {
            deck.fault == Fault.Network -> tr(R.string.fault_network)
            deck.fault == Fault.Missing -> tr(R.string.fault_missing)
            deck.fault != null -> tr(R.string.fault_unreadable)
            deck.stage == Stage.Fetching -> tr(R.string.fetching, (deck.fetched * 100).toInt())
            else -> null
        }
        val below = @Composable { Label(note ?: t.artist, style = Type.small, color = if (deck.fault != null) Ink.red else Ink.soft) }
        val key = @Composable { Label(MusicKey.label(deck.soundingKey, app.settings.keyNotation), style = Type.label, color = keyInk(deck)) }
        if (width >= 250.dp) {
            Column(Modifier.weight(1f), Arrangement.Center) {
                Label(t.title, style = Type.strong)
                below()
            }
            Column(horizontalAlignment = Alignment.End) {
                Label(bpmText(deck), style = Type.heading)
                Row(Modifier.width(96.dp), Arrangement.spacedBy(6.dp, Alignment.End), Alignment.CenterVertically) {
                    key()
                    Remaining(deck, Modifier.width(60.dp).height(15.dp), Paint.Align.RIGHT)
                }
            }
        } else {
            val three = height >= 62.dp
            Column(Modifier.weight(1f), Arrangement.spacedBy(1.dp)) {
                Label(t.title, style = if (three) Type.strong else Type.label)
                if (three || note != null) below()
                if (three || note == null) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(if (three) 8.dp else 6.dp), Alignment.CenterVertically) {
                    Label(bpmText(deck), style = Type.strong)
                    key()
                    Remaining(deck, Modifier.weight(1f).height(16.dp), Paint.Align.RIGHT)
                }
            }
        }
    }
}

@Composable
private fun bpmText(deck: Deck): String = if (deck.bpm > 0) "%.2f".format(java.util.Locale.US, deck.bpm) else if (deck.stage == Stage.Decoding) "···" else "–"

@Composable
private fun Remaining(deck: Deck, modifier: Modifier, align: Paint.Align) {
    val app = LocalApp.current
    val console = app.console
    LiveText(modifier, 14.sp, { if (deck.ending) Ink.red else Ink.text }, align) {
        val f = console.frame
        val rate = deck.sampleRate * (1.0 + deck.tempo)
        val at = f.heard(deck.index, console.clock.longValue)
        if (app.settings.remaining) put('−').time(((f.total(deck.index) - at) / rate).coerceAtLeast(0.0), true) else time((at / rate).coerceAtLeast(0.0), true)
    }
}

/** The deck's letter. With four decks it flips between the two that share a side. */
@Composable
private fun LetterTag(deck: Deck) {
    val app = LocalApp.current
    val console = app.console
    val ink = DECKS[deck.index]
    val other = console.decks[(deck.index + 2) % 4]
    val four = app.settings.fourDecks
    Column(
        Modifier
            .fillMaxHeight()
            .width(30.dp)
            .background(ink.main)
            .then(
                if (four) Modifier.clickable(remember { MutableInteractionSource() }, PressTint, onClickLabel = tr(R.string.switch_deck, other.letter)) {
                    if (deck.index % 2 == 0) console.left = other.index else console.right = other.index
                } else Modifier,
            ),
        Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        Label(deck.letter, style = Type.heading, color = ink.on)
        if (four) Label(other.letter, Modifier.background(DECKS[other.index].main).fillMaxWidth(), Type.small, DECKS[other.index].on, align = TextAlign.Center)
    }
}
