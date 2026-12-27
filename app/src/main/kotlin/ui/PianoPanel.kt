package app.rille.dj.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import app.rille.dj.R
import app.rille.dj.audio.Piano
import app.rille.dj.data.Key as MusicKey

private val SOUND_NAMES = intArrayOf(R.string.piano_grand, R.string.piano_electric, R.string.piano_organ, R.string.piano_synth)
private val Gap = 4.dp

@Composable
fun PianoPanel(piano: Piano, modifier: Modifier = Modifier) {
    val settings = LocalApp.current.settings
    DisposableEffect(piano) {
        piano.open = true
        onDispose {
            piano.open = false
            piano.stop()
        }
    }
    Sized(modifier) { maxWidth, maxHeight ->
        val row = if (maxHeight >= 168.dp) 40.dp else 34.dp
        Column(Modifier.fillMaxSize(), Arrangement.spacedBy(Gap)) {
            Row(Modifier.fillMaxWidth().height(row), Arrangement.spacedBy(Gap), Alignment.CenterVertically) {
                val soundIndex = settings.pianoSound.coerceIn(SOUND_NAMES.indices)
                if (maxWidth >= 600.dp) {
                    Choices(SOUND_NAMES.indices.toList(), soundIndex, piano::choose, { tr(SOUND_NAMES[it]) }, Modifier.weight(3f), height = row)
                } else {
                    val name = tr(SOUND_NAMES[soundIndex])
                    Key(name, { piano.choose(soundIndex + 1) }, Modifier.weight(1.2f).fillMaxHeight(), describe = tr(R.string.piano_sound, name)) { Snug(name, style = Type.label, color = it) }
                }
                val sustain = tr(R.string.piano_sustain)
                Key(sustain, { piano.pedal(!piano.sustain) }, Modifier.weight(1f).fillMaxHeight(), piano.sustain) { Snug(sustain, style = Type.label, color = it) }
                val inKey = tr(R.string.piano_in_key)
                val leader = piano.leader
                Key(
                    inKey, { settings.pianoInKey = !settings.pianoInKey }, Modifier.weight(1f).fillMaxHeight(), settings.pianoInKey,
                    ink = leader?.let { DECKS[it.index].main } ?: Ink.text, describe = tr(R.string.piano_in_key_detail),
                ) { Snug(inKey, style = Type.label, color = it) }
                IconKey(Icons.minus, tr(R.string.piano_lower), { piano.octave(settings.pianoOctave - 1) }, Modifier.width(40.dp).fillMaxHeight(), size = 16.dp, enabled = settings.pianoOctave > 1)
                IconKey(Icons.plus, tr(R.string.piano_higher), { piano.octave(settings.pianoOctave + 1) }, Modifier.width(40.dp).fillMaxHeight(), size = 16.dp, enabled = settings.pianoOctave < 7)
            }
            // One octave and its closing C at least; more where there is room for a finger on every key.
            val whites = (maxWidth / 46.dp).toInt().coerceIn(8, 22)
            Keyboard(piano, 12 * (settings.pianoOctave + 1), whites, Modifier.weight(1f).fillMaxWidth())
        }
    }
}

/** Semitones of the white keys from C. */
private val WHITE = intArrayOf(0, 2, 4, 5, 7, 9, 11)
private fun white(i: Int) = i / 7 * 12 + WHITE[i % 7]
/** Black keys sit a little off the line between their neighbours, as on the real one. */
private fun lean(semitone: Int) = when (semitone % 12) { 1, 6 -> -0.09f; 3, 10 -> 0.09f; else -> 0f }
private const val BLACK_WIDE = 0.62f
private const val BLACK_TALL = 0.6f

@Composable
private fun Keyboard(piano: Piano, first: Int, whites: Int, modifier: Modifier) {
    val settings = LocalApp.current.settings
    val measure = rememberTextMeasurer()
    val base by rememberUpdatedState(first)
    val name = tr(R.string.piano_keys)
    val fingers = remember(piano) { HashMap<PointerId, Int>() }

    val labelStyle = remember { TextStyle(color = Ink.lacquer, fontFamily = Face, fontSize = Type.tiny.fontSize) }
    val octaveLabels = remember(first, whites, labelStyle) {
        (0 until whites step 7).associateWith { i -> measure.measure("C${(first + white(i)) / 12 - 1}", labelStyle) }
    }

    fun noteAt(at: Offset, size: Size): Int {
        val wide = size.width / whites
        if (at.y < size.height * BLACK_TALL) for (i in 0 until whites) {
            val s = white(i) + 1
            if (s % 12 == 5 || s % 12 == 0) continue
            val centre = (i + 1 + lean(s)) * wide
            if (at.x in centre - wide * BLACK_WIDE / 2..centre + wide * BLACK_WIDE / 2 && i < whites - 1) return base + s
        }
        return base + white((at.x / wide).toInt().coerceIn(0, whites - 1))
    }

    Canvas(
        modifier.clip(Corner).semantics { contentDescription = name }.pointerInput(piano, whites) {
            try {
                awaitPointerEventScope {
                    while (true) for (c in awaitPointerEvent().changes) {
                        val before = fingers[c.id]
                        val area = Size(size.width.toFloat(), size.height.toFloat())
                        if (!c.pressed) {
                            if (before != null) {
                                fingers.remove(c.id)
                                if (before !in fingers.values) piano.up(before)
                                c.consume()
                            }
                        } else {
                            val raw = noteAt(c.position, area)
                            val note = piano.inKey(raw)
                            if (note != before) {
                                fingers[c.id] = note
                                if (before != null && before !in fingers.values) piano.up(before)
                                // Further down the key is a harder blow, computed from the physical key pressed.
                                val tall = if (MusicKey.has(0, raw)) area.height else area.height * BLACK_TALL
                                piano.down(note, 0.4f + 0.6f * (c.position.y / tall).coerceIn(0f, 1f))
                            }
                            c.consume()
                        }
                    }
                }
            } finally {
                fingers.values.forEach(piano::up)
                fingers.clear()
            }
        },
    ) {
        val wide = size.width / whites
        val gap = 1.dp.toPx()
        val round = CornerRadius(4.dp.toPx())
        val leader = piano.leader
        val key = leader?.soundingKey ?: -1
        val hue = leader?.let { DECKS[it.index] }
        val guide = settings.pianoInKey
        val dot = 3.dp.toPx()
        for (i in 0 until whites) {
            val note = first + white(i)
            val fits = MusicKey.has(key, note)
            val x = i * wide
            val sunk = note in piano.held
            drawRoundRect(if (sunk) hue?.main ?: Ink.soft else if (note > Piano.HIGH || guide && !fits) Ink.faint else Ink.text, Offset(x + gap / 2, -round.y), Size(wide - gap, size.height + round.y), round)
            if (key >= 0 && fits && !sunk && hue != null) drawCircle(hue.deep, dot, Offset(x + wide / 2, size.height - 9.dp.toPx()))
            octaveLabels[i]?.let { t ->
                drawText(t, topLeft = Offset(x + (wide - t.size.width) / 2, size.height - 16.dp.toPx() - t.size.height))
            }
        }
        for (i in 0 until whites - 1) {
            val s = white(i) + 1
            if (s % 12 == 5 || s % 12 == 0) continue
            val note = first + s
            val fits = MusicKey.has(key, note)
            val w = wide * BLACK_WIDE
            val h = size.height * BLACK_TALL
            val x = (i + 1 + lean(s)) * wide - w / 2
            val sunk = note in piano.held
            drawRoundRect(Ink.lacquer, Offset(x - gap, -round.y), Size(w + gap * 2, h + round.y + gap), round)
            drawRoundRect(if (sunk) hue?.main ?: Ink.soft else if (guide && !fits) Ink.pressed else Ink.raised, Offset(x, -round.y), Size(w, h + round.y), round)
            if (key >= 0 && fits && !sunk && hue != null) drawCircle(hue.main, dot, Offset(x + w / 2, h - 9.dp.toPx()))
        }
    }
}
