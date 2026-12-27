package app.rille.dj.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.rille.dj.R
import app.rille.dj.audio.Console
import app.rille.dj.audio.Deck
import app.rille.dj.audio.Effect
import app.rille.dj.audio.SamplerBank
import app.rille.dj.audio.Stage
import app.rille.dj.data.Key as MusicKey
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** What the panel under the decks shows. `Decks` only appears where the platters had no room of their own. */
enum class Tab(val title: Int, val glyph: Glyph) {
    Decks(R.string.tab_decks, Icons.disc), Mix(R.string.tab_mix, Icons.sliders), Cues(R.string.tab_cues, Icons.flag), Loops(R.string.tab_loops, Icons.loop),
    Fx(R.string.tab_fx, Icons.echo), Sampler(R.string.tab_sampler, Icons.pads), Piano(R.string.tab_piano, Icons.piano),
}

private val Gap = 4.dp

/** Lays [count] equal keys out in whichever grid leaves them closest to finger-sized squares. */
@Composable
fun KeyGrid(count: Int, modifier: Modifier = Modifier, columns: List<Int> = listOf(8, 4, 2), cell: @Composable (Int, Modifier) -> Unit) = Sized(modifier) { maxWidth, maxHeight ->
    val best = columns.maxByOrNull { c -> min(maxWidth.value / c, maxHeight.value / ((count + c - 1) / c) * 1.25f) } ?: 4
    val rows = (count + best - 1) / best
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(Gap)) {
        for (r in 0 until rows) Row(Modifier.weight(1f).fillMaxWidth(), Arrangement.spacedBy(Gap)) {
            for (c in 0 until best) {
                val i = r * best + c
                if (i < count) cell(i, Modifier.weight(1f).fillMaxHeight()) else Box(Modifier.weight(1f))
            }
        }
    }
}

// --- hot cues ------------------------------------------------------------------------------------

@Composable
fun CuesPanel(deck: Deck, editing: Boolean, modifier: Modifier = Modifier) {
    val rename = remember { mutableIntStateOf(-1) }
    KeyGrid(Deck.CUES, modifier, listOf(4, 2, 8)) { i, m ->
        val c = deck.cues[i]
        val name = tr(R.string.cue_n, i + 1)
        Key(
            name, { if (editing) deck.cueDelete(i) else deck.cuePress(i) }, m, on = c != null, ink = CUES[i], enabled = deck.loaded,
            onUp = { if (!editing) deck.cueRelease(i) },
            onHold = if (editing && c != null) ({ rename.intValue = i }) else null,
        ) { ink ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (editing && c != null) Icon(Icons.close, null, tint = ink, size = 18.dp)
                else Label("${i + 1}", style = Type.heading, color = if (c == null) Ink.faint else ink)
                val sub = when {
                    c == null -> null
                    c.name.isNotEmpty() -> c.name
                    c.loopEnd > c.frame -> tr(R.string.loop)
                    else -> null
                }
                if (sub != null) Label(sub, Modifier.padding(horizontal = 3.dp), Type.tiny, ink)
            }
        }
    }
    val slot = rename.intValue
    if (slot >= 0) TextSheet(tr(R.string.cue_name), deck.cues[slot]?.name.orEmpty(), tr(R.string.cue_name_hint), { rename.intValue = -1 }) { deck.cueRename(slot, it.take(12)) }
}

@Composable
fun TextSheet(title: String, value: String, hint: String, onClose: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(value) }
    Sheet(onClose, title) {
        Field(text, { text = it }, hint, Modifier.fillMaxWidth().padding(horizontal = 20.dp), onAction = { onSave(text); onClose() }, focus = true)
        TextButton(tr(R.string.save), { onSave(text); onClose() }, Modifier.padding(20.dp).fillMaxWidth(), primary = true)
    }
}

// --- loops ---------------------------------------------------------------------------------------

private val LOOPS = doubleArrayOf(0.25, 0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 32.0)
private val ROLLS = doubleArrayOf(0.0625, 0.125, 0.25, 0.375, 0.5, 0.75, 1.0, 2.0)

fun beatsLabel(b: Double): String = when (b) {
    0.0625 -> "1/16"
    0.125 -> "1/8"
    0.25 -> "1/4"
    0.375 -> "3/8"
    0.5 -> "1/2"
    0.75 -> "3/4"
    else -> if (abs(b - b.roundToInt()) < 0.01) b.roundToInt().toString() else ((b * 100).roundToInt() / 100.0).toString()
}

@Composable
fun LoopsPanel(deck: Deck, modifier: Modifier = Modifier) = Sized(modifier) { maxWidth, maxHeight ->
    val ink = DECKS[deck.index].main
    var rolls by rememberSaveable { mutableStateOf(false) }
    val roomy = maxHeight >= 168.dp
    val inLabel = tr(R.string.loop_in)
    val outLabel = tr(R.string.loop_out)
    val rollLabel = tr(R.string.roll_mode)
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(Gap)) {
        val sizes = if (rolls) ROLLS else LOOPS
        KeyGrid(8, Modifier.weight(if (roomy) 2f else 1.7f).fillMaxWidth(), listOf(4, 8)) { i, m ->
            val b = sizes[i]
            val on = if (rolls) deck.rolling && abs(deck.loopBeats - b) < 0.01 else deck.looping && !deck.rolling && abs(deck.loopBeats - b) < 0.02
            Key(beatsLabel(b), { if (rolls) deck.roll(b) else deck.loop(b) }, m, on, ink, deck.loaded, onUp = { if (rolls) deck.rollEnd() }, describe = tr(if (rolls) R.string.roll_of else R.string.loop_of, beatsLabel(b)))
        }
        val tools = listOf<@Composable (Modifier) -> Unit>(
            { Key(inLabel, deck::loopIn, it, enabled = deck.loaded, describe = inLabel) { c -> Snug(inLabel, Modifier.padding(horizontal = 2.dp), Type.label, c) } },
            { Key(outLabel, deck::loopOut, it, enabled = deck.loaded, describe = outLabel) { c -> Snug(outLabel, Modifier.padding(horizontal = 2.dp), Type.label, c) } },
            { IconKey(Icons.loop, tr(R.string.loop_toggle), deck::loopToggle, it, deck.looping, ink, deck.hasLoop, size = 18.dp) },
            { Key("÷2", { deck.loopScale(0.5) }, it, enabled = deck.hasLoop, describe = tr(R.string.loop_half)) { c -> Snug("÷2", style = Type.strong, color = c) } },
            { Key("×2", { deck.loopScale(2.0) }, it, enabled = deck.hasLoop, describe = tr(R.string.loop_double)) { c -> Snug("×2", style = Type.strong, color = c) } },
            { Key(rollLabel, { rolls = !rolls }, it, rolls, Ink.text, describe = rollLabel) { c -> Snug(rollLabel, Modifier.padding(horizontal = 2.dp), Type.label, c) } },
        )
        val jumps = listOf<@Composable (Modifier) -> Unit>(
            { Key("−16", { deck.jump(-16.0) }, it, enabled = deck.loaded, describe = tr(R.string.jump_back, 16)) { c -> Snug("−16", style = Type.label, color = c) } },
            { Key("−4", { deck.jump(-4.0) }, it, enabled = deck.loaded, describe = tr(R.string.jump_back, 4)) { c -> Snug("−4", style = Type.label, color = c) } },
            { Key("+4", { deck.jump(4.0) }, it, enabled = deck.loaded, describe = tr(R.string.jump_forward, 4)) { c -> Snug("+4", style = Type.label, color = c) } },
            { Key("+16", { deck.jump(16.0) }, it, enabled = deck.loaded, describe = tr(R.string.jump_forward, 16)) { c -> Snug("+16", style = Type.label, color = c) } },
        )
        val lines = when {
            maxWidth < 196.dp && maxHeight >= 220.dp -> listOf(tools.take(3), tools.drop(3), jumps)
            maxWidth < 196.dp -> listOf(tools.take(3), tools.drop(3))
            roomy -> listOf(tools.take(5), jumps + tools.last())
            else -> listOf(tools)
        }
        for (line in lines) Row(Modifier.weight(1f).fillMaxWidth(), Arrangement.spacedBy(Gap)) { for (key in line) key(Modifier.weight(1f).fillMaxHeight()) }
    }
}

// --- mixer channel -------------------------------------------------------------------------------

@Composable
private fun Band(label: String, value: Float, onTurn: (Float) -> Unit, size: Dp, ink: Color, modifier: Modifier = Modifier, killed: Boolean = false, onLabel: (() -> Unit)? = null) =
    Column(modifier, Arrangement.Center, Alignment.CenterHorizontally) {
        Knob(value, onTurn, label, Modifier.fillMaxWidth(), size, ink = ink, dead = killed)
        Snug(
            label,
            Modifier
                .then(if (onLabel != null) Modifier.clip(Corner).background(if (killed) Ink.red else Color.Transparent).clickable(remember { MutableInteractionSource() }, PressTint, role = Role.Switch, onClick = onLabel) else Modifier)
                .padding(horizontal = 4.dp, vertical = 3.dp),
            Type.tiny, if (killed) Ink.lacquer else Ink.soft,
        )
    }

/** Knobs and fader of one channel, fader towards the centre of the console. */
@Composable
fun Channel(deck: Deck, mirrored: Boolean, modifier: Modifier = Modifier) = Sized(modifier) { maxWidth, maxHeight ->
    val ink = DECKS[deck.index].main
    val console = LocalApp.current.console
    val faderWidth = if (maxWidth >= 150.dp) 44.dp else 36.dp
    val room = maxWidth - faderWidth - 6.dp
    val knobs: List<@Composable (Dp, Modifier) -> Unit> = listOf(
        { s, m -> Band(tr(R.string.eq_high), deck.high, { deck.turnEq(2, it) }, s, ink, m, deck.kills[2]) { deck.toggleKill(2) } },
        { s, m -> Band(tr(R.string.eq_mid), deck.mid, { deck.turnEq(1, it) }, s, ink, m, deck.kills[1]) { deck.toggleKill(1) } },
        { s, m -> Band(tr(R.string.eq_low), deck.low, { deck.turnEq(0, it) }, s, ink, m, deck.kills[0]) { deck.toggleKill(0) } },
        { s, m -> Band(tr(R.string.filter), deck.filter, deck::turnFilter, s, ink, m) },
        { s, m -> Band(tr(R.string.trim), deck.trim, deck::turnTrim, s, Ink.text, m) },
    )
    val caption = with(LocalDensity.current) { Type.tiny.fontSize.toDp() } * 1.22f + 6.5.dp
    val row = 24.dp + caption
    // As many columns as the names need, as many rows as the height allows; gain only when there is room to spare.
    val columns = when {
        room >= 176.dp && maxHeight < row * 2.6f -> 4
        room >= 100.dp -> 2
        maxHeight >= row * 4 || room < 66.dp -> 1
        else -> 2
    }
    val order = when (columns) {
        4 -> listOf(0, 1, 2, 3)
        1 -> if (maxHeight >= row * 5.4f) listOf(4, 0, 1, 2, 3) else listOf(0, 1, 2, 3)
        else -> if (maxHeight >= row * 3 + 24.dp) listOf(4, 0, 3, 1, -1, 2) else listOf(0, 1, 2, 3)
    }
    val rows = (order.size + columns - 1) / columns
    val knob = min(maxHeight.value / rows - caption.value, room.value / columns - 4f).coerceIn(22f, 56f).dp
    val parts = listOf<@Composable () -> Unit>(
        {
            Column(Modifier.width(room).fillMaxHeight(), Arrangement.SpaceEvenly) {
                for (r in 0 until rows) Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                    for (c in 0 until columns) {
                        val i = order.getOrElse(r * columns + if (mirrored) columns - 1 - c else c) { -2 }
                        if (i >= 0) knobs[i](knob, Modifier.weight(1f))
                        else if (i == -1) Box(Modifier.weight(1f), Alignment.Center) { Cueing(deck, Modifier.width(48.dp).height(36.dp)) }
                    }
                }
            }
        },
        { Fader(deck.fader, deck::moveFader, tr(R.string.volume_of, deck.letter), Modifier.width(faderWidth).fillMaxHeight(), ink, level = { loudness(console, deck.index) }) },
    )
    Row(Modifier.fillMaxSize(), Arrangement.spacedBy(6.dp)) { (if (mirrored) parts.reversed() else parts).forEach { it() } }
}

/** Channel level on a dB scale: the bottom of the fader is -42 dB. */
private fun loudness(console: Console, deck: Int): Float {
    val v = maxOf(console.frame.levelL(deck), console.frame.levelR(deck))
    return if (v <= 0.008f) 0f else (1 + kotlin.math.log10(v) * 20 / 42).coerceIn(0f, 1f)
}

@Composable
fun Cueing(deck: Deck, modifier: Modifier = Modifier) =
    IconKey(Icons.phones, tr(R.string.phones_of, deck.letter), deck::togglePfl, modifier, deck.pfl, Ink.warn, size = 20.dp)

// --- effects -------------------------------------------------------------------------------------

@Composable
fun effectName(type: Int) = tr(FX_NAMES[type.coerceIn(FX_NAMES.indices)])

private val FX_NAMES = intArrayOf(
    R.string.fx_echo, R.string.fx_pingpong, R.string.fx_dub, R.string.fx_reverb, R.string.fx_flanger, R.string.fx_phaser, R.string.fx_sweep, R.string.fx_gate,
    R.string.fx_roll, R.string.fx_crush, R.string.fx_drive, R.string.fx_noise,
)
private val FX_NOTES = intArrayOf(
    R.string.fx_echo_note, R.string.fx_pingpong_note, R.string.fx_dub_note, R.string.fx_reverb_note, R.string.fx_flanger_note, R.string.fx_phaser_note, R.string.fx_sweep_note,
    R.string.fx_gate_note, R.string.fx_roll_note, R.string.fx_crush_note, R.string.fx_drive_note, R.string.fx_noise_note,
)

@Composable
fun FxPanel(fx: Effect, modifier: Modifier = Modifier) = Sized(modifier) { _, maxHeight ->
    val app = LocalApp.current
    var choosing by remember { mutableStateOf(false) }
    val roomy = maxHeight >= 150.dp
    val name = effectName(fx.type)
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(Gap)) {
        Row(Modifier.fillMaxWidth().height(38.dp), Arrangement.spacedBy(Gap)) {
            Key(name, { choosing = true }, Modifier.weight(1f).fillMaxHeight(), describe = tr(R.string.fx_choose, fx.unit + 1)) { ink ->
                Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Snug(name, color = ink) }
                    Icon(Icons.down, null, tint = Ink.soft, size = 14.dp)
                }
            }
            Key(tr(R.string.fx_on), { fx.latch(!fx.latched) }, Modifier.width(52.dp).fillMaxHeight(), fx.latched, Ink.text, describe = tr(R.string.fx_latch))
        }
        XyPad(fx, Modifier.weight(1f).fillMaxWidth())
        Row(Modifier.fillMaxWidth().height(if (roomy) 34.dp else 26.dp), Arrangement.spacedBy(2.dp)) {
            val channels = if (app.settings.fourDecks) listOf(0, 1, 2, 3, 4, 5) else listOf(0, 1, 4, 5)
            for (c in channels) {
                val on = fx.routing and (1 shl c) != 0
                val letter = when (c) {
                    4 -> "S"
                    5 -> "M"
                    else -> "ABCD"[c].toString()
                }
                Key(letter, { fx.route(c) }, Modifier.weight(1f).fillMaxHeight(), on, if (c < 4) DECKS[c].main else Ink.text, describe = tr(R.string.fx_route, if (c == 4) tr(R.string.tab_sampler) else if (c == 5) tr(R.string.master) else letter)) { col ->
                    Snug(letter, style = if (roomy) Type.strong else Type.tiny, color = col)
                }
            }
        }
    }
    if (choosing) Sheet({ choosing = false }, tr(R.string.fx_title, fx.unit + 1)) {
        for (i in 0 until Effect.COUNT) SheetRow(effectName(i), { fx.choose(i); choosing = false }, detail = tr(FX_NOTES[i]), trailing = { if (fx.type == i) Icon(Icons.check, null, size = 18.dp) })
    }
}

/** Touch to hear the effect; slide for amount across and mix upwards. */
@Composable
private fun XyPad(fx: Effect, modifier: Modifier) {
    val timed = fx.type in Effect.TIMED
    Sized(modifier.clip(Corner).background(Ink.well)) { _, maxHeight ->
        val compact = maxHeight < 88.dp
        val name = tr(R.string.fx_pad, fx.unit + 1)
        Canvas(
            Modifier.fillMaxSize().semantics { contentDescription = name }.pointerInput(fx) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    fun at(p: Offset) = fx.move((p.x / size.width), 1 - p.y / size.height)
                    at(down.position)
                    fx.hold(true)
                    try {
                        while (true) {
                            val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
                            c.consume()
                            at(c.position)
                        }
                    } finally {
                        fx.hold(false)
                    }
                }
            },
        ) {
            val p = Offset(fx.amount * size.width, (1 - fx.wet) * size.height)
            val c = if (fx.on) Ink.text else Ink.faint
            drawLine(Ink.line, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1.dp.toPx())
            drawLine(Ink.line, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1.dp.toPx())
            drawRect(c, Offset(0f, p.y), Size(size.width, size.height - p.y), alpha = if (fx.on) 0.14f else 0.05f)
            drawLine(c, Offset(p.x, 0f), Offset(p.x, size.height), 1.dp.toPx(), alpha = 0.7f)
            drawLine(c, Offset(0f, p.y), Offset(size.width, p.y), 1.dp.toPx(), alpha = 0.7f)
            drawCircle(c, if (fx.on) 9.dp.toPx() else 6.dp.toPx(), p)
        }
        if (timed) Row(Modifier.align(Alignment.BottomStart).padding(if (compact) 2.dp else 4.dp).clip(Corner).background(Ink.raised), verticalAlignment = Alignment.CenterVertically) {
            val i = Effect.BEATS.indexOfFirst { it >= fx.beats - 0.001f }.coerceAtLeast(0)
            val bh = if (compact) 26.dp else 40.dp
            val bw = if (compact) 28.dp else 38.dp
            IconButton(Icons.minus, tr(R.string.fx_shorter), { fx.time(Effect.BEATS[(i - 1).coerceAtLeast(0)]) }, Modifier.size(bw, bh), size = if (compact) 12.dp else 14.dp)
            Snug(beatsLabel(fx.beats.toDouble()), Modifier.width(if (compact) 24.dp else 28.dp), if (compact) Type.tiny else Type.strong)
            IconButton(Icons.plus, tr(R.string.fx_longer), { fx.time(Effect.BEATS[(i + 1).coerceAtMost(Effect.BEATS.size - 1)]) }, Modifier.size(bw, bh), size = if (compact) 12.dp else 14.dp)
        }
    }
}

// --- sampler -------------------------------------------------------------------------------------

private val PAD_NAMES = intArrayOf(
    R.string.pad_horn, R.string.pad_siren, R.string.pad_laser, R.string.pad_riser, R.string.pad_drop, R.string.pad_impact, R.string.pad_scratch, R.string.pad_rewind,
    R.string.pad_kick, R.string.pad_808, R.string.pad_snare, R.string.pad_clap, R.string.pad_hat, R.string.pad_openhat, R.string.pad_crash, R.string.pad_tom,
    R.string.pad_hats, R.string.pad_shaker, R.string.pad_congas, R.string.pad_drums, R.string.pad_bass, R.string.pad_chords, R.string.pad_air, R.string.pad_roll,
)
private val BANKS = intArrayOf(R.string.bank_live, R.string.bank_drums, R.string.bank_loops, R.string.bank_yours)

@Composable
fun SamplerPanel(sampler: SamplerBank, editing: Boolean, modifier: Modifier = Modifier) {
    var bank by rememberSaveable { mutableIntStateOf(0) }
    var edited by remember { mutableIntStateOf(-1) }
    val pick = rememberAudioPicker { uri, name -> if (edited >= 0) sampler.assign(edited, uri, name); edited = -1 }
    Sized(modifier) { _, maxHeight ->
        val tall = maxHeight >= 168.dp
        Column(Modifier.fillMaxSize(), Arrangement.spacedBy(Gap)) {
            Row(Modifier.fillMaxWidth().height(if (tall) 40.dp else 34.dp), Arrangement.spacedBy(Gap), Alignment.CenterVertically) {
                Choices(listOf(0, 1, 2, 3), bank, { bank = it }, { tr(BANKS[it]) }, Modifier.weight(1f), height = if (tall) 40.dp else 34.dp)
                IconKey(Icons.stop, tr(R.string.sampler_stop), sampler::stop, Modifier.width(44.dp).fillMaxHeight(), size = 16.dp)
            }
            KeyGrid(8, Modifier.weight(1f).fillMaxWidth(), listOf(4, 8)) { i, m ->
                val slot = bank * 8 + i
                val p = sampler.pads[slot]
                val name = when {
                    p == null -> tr(R.string.pad_empty)
                    p.name.isNotEmpty() -> p.name
                    else -> PAD_NAMES.getOrNull(slot)?.let { tr(it) } ?: "${i + 1}"
                }
                val sounding = sampler.active and (1L shl slot) != 0L
                Key(
                    name, { if (editing || p == null) { edited = slot; if (p == null) pick() } else sampler.down(slot) }, m, on = sounding,
                    onUp = { if (!editing) sampler.up(slot) }, base = if (p == null) Ink.panel else Ink.raised,
                ) { ink ->
                    if (p == null) Icon(Icons.plus, null, tint = Ink.faint, size = 16.dp)
                    else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        // A single word shrinks to fit; several may take a second line.
                        if (' ' in name) Label(name, Modifier.padding(horizontal = 4.dp), Type.label, ink, lines = 2, align = TextAlign.Center)
                        else Snug(name, Modifier.padding(horizontal = 3.dp), Type.label, ink)
                        if (p.mode == 2) Icon(Icons.loop, null, Modifier.padding(top = 3.dp), if (sounding) ink else Ink.faint, 14.dp)
                    }
                }
            }
        }
    }
    if (editing && edited >= 0) sampler.pads[edited]?.let { p -> PadSheet(sampler, p, PAD_NAMES.getOrNull(p.slot)?.let { tr(it) }.orEmpty(), { edited = -1 }, pick) }
}

@Composable
private fun PadSheet(sampler: SamplerBank, pad: app.rille.dj.data.Pad, factory: String, onClose: () -> Unit, onReplace: () -> Unit) {
    var name by remember { mutableStateOf(pad.name.ifEmpty { factory }) }
    Sheet({ if (name != pad.name && name != factory) sampler.pads[pad.slot]?.let { sampler.put(it.copy(name = name.trim()), reload = false) }; onClose() }, tr(R.string.pad_title, pad.slot % 8 + 1)) {
        Column(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(14.dp)) {
            Field(name, { name = it.take(24) }, tr(R.string.pad_name), Modifier.fillMaxWidth())
            Choices(listOf(0, 1, 2), pad.mode.coerceIn(0, 2), { sampler.put(pad.copy(mode = it), reload = false) }, { tr(intArrayOf(R.string.pad_once, R.string.pad_hold, R.string.pad_loop)[it.coerceIn(0, 2)]) }, Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label(tr(R.string.volume), Modifier.width(80.dp), Type.body, Ink.soft)
                Slider(pad.gain / 1.5f, { sampler.put(pad.copy(gain = it * 1.5f), reload = false) }, tr(R.string.volume), Modifier.weight(1f))
            }
        }
        SheetRow(tr(R.string.pad_replace), onReplace, Icons.folder)
        SheetRow(tr(R.string.pad_remove), { sampler.remove(pad.slot); onClose() }, Icons.trash, danger = true)
    }
}

// --- transport and tempo -------------------------------------------------------------------------

@Composable
fun Transport(deck: Deck, mirrored: Boolean, modifier: Modifier = Modifier) {
    val ink = DECKS[deck.index].main
    val cueLabel = tr(R.string.cue_short)
    val syncLabel = tr(R.string.sync_short)
    val parts = listOf<@Composable (Modifier) -> Unit>(
        { m ->
            Key(cueLabel, deck::cueDown, m, deck.cueing, Ink.warn, deck.loaded, onUp = deck::cueUp, describe = tr(R.string.cue_button, deck.letter)) {
                Label(cueLabel, style = Type.heading, color = if (deck.cueing) it else if (deck.loaded && !deck.playing) Ink.warn else it)
            }
        },
        { m ->
            IconKey(
                if (deck.playing && !deck.cueing) Icons.pause else Icons.play, tr(if (deck.playing) R.string.pause_deck else R.string.play_deck, deck.letter), deck::toggle, m,
                deck.playing && !deck.cueing || deck.eager, Ink.go, deck.loaded || deck.stage == Stage.Fetching, 24.dp,
            )
        },
        { m ->
            Key(
                syncLabel, deck::toggleSync, m, deck.synced, ink, onHold = deck::lead, describe = tr(R.string.sync_button, deck.letter),
            ) { Snug(if (deck.leader) tr(R.string.master) else syncLabel, Modifier.padding(horizontal = 4.dp), Type.strong, it) }
        },
    )
    val weights = listOf(1f, 1.35f, 1.05f)
    val order = if (mirrored) listOf(2, 1, 0) else listOf(0, 1, 2)
    Row(modifier, Arrangement.spacedBy(Gap)) { for (i in order) parts[i](Modifier.weight(weights[i]).fillMaxHeight()) }
}

@Composable
fun TempoColumn(deck: Deck, modifier: Modifier = Modifier) {
    val app = LocalApp.current
    val range = app.settings.tempoRange / 100f
    val ink = DECKS[deck.index].main
    Column(modifier, Arrangement.spacedBy(2.dp), Alignment.CenterHorizontally) {
        val percent = deck.tempo * 100
        val shown = if (abs(percent) < 0.005f) "0.0" else (if (percent > 0) "+" else "−") + ((abs(percent) * 10).roundToInt() / 10f)
        Label(shown, style = Type.tiny, color = if (abs(percent) < 0.005f) Ink.faint else Ink.text, align = TextAlign.Center)
        // Pulling down speeds up, as on any deck.
        Fader(
            -(deck.tempo / range).coerceIn(-1f, 1f), { deck.changeTempo(-it * range) }, tr(R.string.tempo_of, deck.letter), Modifier.weight(1f).fillMaxWidth(), ink, centred = true,
            reset = 0f, fine = true, capHeight = 22.dp,
        )
    }
}

@Composable
fun MasterKnobs(console: Console, modifier: Modifier = Modifier) = Row(modifier, Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
    val m = console.mixer
    Turn(tr(R.string.master), m.master, m::moveMaster, 0.8f)
    if (LocalApp.current.settings.phonesMode != 0) {
        Turn(tr(R.string.phones), m.phonesGain, m::turnPhones, 0.8f)
        Turn(tr(R.string.phones_mix), m.phonesMix, m::turnPhonesMix, 0f)
    }
}

@Composable
private fun Turn(label: String, value: Float, onTurn: (Float) -> Unit, reset: Float) = Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
    Label(label, style = Type.small, color = Ink.soft)
    Knob(value, onTurn, label, size = 40.dp, centred = false, from = 0f, reset = reset)
}

/** Key of the deck, green when it blends with what is playing on another one. */
@Composable
fun keyInk(deck: Deck): Color {
    val other = LocalApp.current.console.reference(deck)
    val k = deck.soundingKey
    return if (other != null && k >= 0 && other.soundingKey >= 0) if (MusicKey.blends(k, other.soundingKey)) Ink.go else Ink.soft else Ink.soft
}
