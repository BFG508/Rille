package app.rille.dj.ui

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import app.rille.dj.R
import app.rille.dj.audio.Console
import app.rille.dj.audio.Deck
import app.rille.dj.audio.EngineFrame
import app.rille.dj.audio.Stage
import app.rille.dj.data.Wave
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Which edge the waveform stands on. Two decks face each other across a shared line. */
enum class Stand { Bottom, Top, Middle }

private val painter = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "wave-tiles").apply { priority = Thread.NORM_PRIORITY - 1 } }.asCoroutineDispatcher()

private fun mix(a: Int, b: Int, t: Float): Int {
    val k = (t * 256).toInt()
    val r = ((a shr 16 and 255) * (256 - k) + (b shr 16 and 255) * k) shr 8
    val g = ((a shr 8 and 255) * (256 - k) + (b shr 8 and 255) * k) shr 8
    val l = ((a and 255) * (256 - k) + (b and 255) * k) shr 8
    return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or l
}

/** Bass, mids and highs in three strengths of the deck's colour. */
class WaveInk(deck: DeckInk) {
    val low = deck.deep.toArgb()
    val mid = deck.main.toArgb()
    val high = mix(deck.main.toArgb(), 0xFFFFFFFF.toInt(), 0.78f)
}

/** Paints one column of the waveform into [px], growing from [Stand]. Edges are blended, not stepped. */
private fun column(px: IntArray, w: Int, h: Int, x: Int, low: Float, mid: Float, high: Float, ink: WaveInk, stand: Stand) {
    val span = if (stand == Stand.Middle) h / 2f else h.toFloat()
    val a = low * 0.97f * span
    val b = mid * 0.80f * span
    val c = high * 0.55f * span
    val top = max(a, max(b, c))
    val n = min(ceil(top).toInt(), span.toInt())
    for (i in 0 until n) {
        val y = i.toFloat()
        var colour = ink.low
        var cover = (a - y).coerceIn(0f, 1f)
        val m = (b - y).coerceIn(0f, 1f)
        if (m > 0) {
            colour = if (cover > 0) mix(colour, ink.mid, m) else ink.mid
            cover = max(cover, m)
        }
        val t = (c - y).coerceIn(0f, 1f)
        if (t > 0) {
            colour = if (cover > 0) mix(colour, ink.high, t) else ink.high
            cover = max(cover, t)
        }
        val alpha = (cover * 255).toInt()
        val value = if (alpha >= 255) colour else {
            // Premultiplied, as bitmaps expect.
            (alpha shl 24) or ((colour shr 16 and 255) * alpha / 255 shl 16) or ((colour shr 8 and 255) * alpha / 255 shl 8) or ((colour and 255) * alpha / 255)
        }
        when (stand) {
            Stand.Bottom -> px[(h - 1 - i) * w + x] = value
            Stand.Top -> px[i * w + x] = value
            Stand.Middle -> {
                px[(h / 2 - 1 - i).coerceAtLeast(0) * w + x] = value
                px[(h / 2 + i).coerceAtMost(h - 1) * w + x] = value
            }
        }
    }
}

private fun bitmap(px: IntArray, w: Int, h: Int): Bitmap {
    val b = createBitmap(w, h)
    // copyPixelsFromBuffer takes premultiplied ABGR; swapping here is far cheaper than setPixels.
    for (i in px.indices) {
        val v = px[i]
        if (v != 0) px[i] = (v and 0xFF00FF00.toInt()) or (v shr 16 and 0xFF) or (v and 0xFF shl 16)
    }
    b.copyPixelsFromBuffer(java.nio.IntBuffer.wrap(px))
    return b
}

/** Scrolling waveform cut in bitmaps that are painted once and then only moved. */
private class Tiles(private val scope: CoroutineScope, private val stand: Stand, private val ink: WaveInk) {
    private class Tile(val image: Bitmap?, val columns: Int)

    var wave: Wave? = null
        set(value) {
            if (field === value) return
            // The final analysis replaces the live waveform with an identical one: keep what is drawn.
            if (value == null || field?.complete != false) cache.clear()
            field = value
        }
    @Volatile var height = 0
        set(value) {
            if (field != value) cache.clear()
            field = value
        }
    /** The strength of zoom on screen; tiles asked for at any other are out of date. */
    @Volatile var level = 0

    private val cache = object : LinkedHashMap<Int, Tile>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Tile>?) = size > 40
    }
    private val busy = HashSet<Long>()
    val painted = mutableIntStateOf(0)

    /** [level] n means 2^n columns per pixel; negative levels interpolate. */
    fun get(index: Int): Bitmap? {
        val w = wave ?: return null
        val level = level
        val h = height
        val key = (level + 4) * 100_000 + index
        val span = columnsPerTile(level)
        val have = w.columns.coerceAtMost((index + 1) * span)
        if (have <= index * span) return null
        val t = cache[key]
        val ticket = key * 1000L + h
        if ((t == null || t.columns < have && (have - t.columns > span / 12 || w.complete)) && busy.add(ticket)) {
            scope.launch {
                // Zoom or size may have changed while this one was waiting its turn.
                val image = withContext(painter) { if (h == height && level == this@Tiles.level) paint(w, level, index, have, h) else null }
                busy -= ticket
                if (image == null) return@launch
                if (wave === w) {
                    if (height == h) cache[key] = Tile(image, have)
                    painted.intValue++
                }
            }
        }
        return t?.image
    }

    private fun paint(w: Wave, level: Int, index: Int, have: Int, h: Int): Bitmap {
        val px = IntArray(TILE * h)
        val b = w.bytes
        val first = index * columnsPerTile(level)
        // One column past the tile is needed to blend its last pixel into the next tile.
        val known = min(w.columns, b.size / 3)
        fun at(c: Int, band: Int) = if (c in 0 until known) (b[c * 3 + band].toInt() and 0xff) / 255f else 0f
        for (x in 0 until TILE) {
            if (level >= 0) {
                val a = first + (x shl level)
                if (a >= have) break
                var l = 0f
                var m = 0f
                var g = 0f
                for (c in a until a + (1 shl level)) {
                    l = max(l, at(c, 0))
                    m = max(m, at(c, 1))
                    g = max(g, at(c, 2))
                }
                column(px, TILE, h, x, l, m, g, ink, stand)
            } else {
                val f = first + (x + 0.5f) / (1 shl -level) - 0.5f
                val i = floor(f).toInt()
                if (i >= have) break
                val t = f - i
                column(px, TILE, h, x, at(i, 0) * (1 - t) + at(i + 1, 0) * t, at(i, 1) * (1 - t) + at(i + 1, 1) * t, at(i, 2) * (1 - t) + at(i + 1, 2) * t, ink, stand)
            }
        }
        return bitmap(px, TILE, h)
    }

    companion object {
        const val TILE = 512
        fun columnsPerTile(level: Int) = if (level >= 0) TILE shl level else TILE shr -level
    }
}

/** Pixels per second of music heard, before zoom. */
private const val PACE = 104f

@Composable
fun WaveStrip(deck: Deck, stand: Stand, modifier: Modifier = Modifier) {
    val app = LocalApp.current
    val console = app.console
    val scope = rememberCoroutineScope()
    val ink = DECKS[deck.index]
    val tiles = remember(deck, stand) { Tiles(scope, stand, WaveInk(ink)) }
    val faces = LocalFaces.current
    val flag = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER } }
    val image = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    val rect = remember { RectF() }
    val cuePath = remember { Path() }
    val settings = app.settings
    val description = tr(R.string.wave_of, deck.letter)
    Canvas(
        modifier
            .clipToBounds()
            .semantics { contentDescription = description }
            .pointerInput(deck) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!deck.loaded) return@awaitEachGesture
                    down.consume()
                    var held = false
                    var travelled = 0.0
                    var moved = 0f
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val fingers = event.changes.count { it.pressed }
                            if (fingers == 0) break
                            if (fingers > 1) {
                                if (held) {
                                    deck.letGo()
                                    held = false
                                }
                                val z = event.calculateZoom()
                                if (z != 1f) settings.waveZoom = (settings.waveZoom * z).coerceIn(0.2f, 6f)
                                event.changes.forEach { it.consume() }
                                moved = Float.MAX_VALUE
                                continue
                            }
                            if (moved == Float.MAX_VALUE) continue
                            val c = event.changes.firstOrNull { it.id == down.id } ?: break
                            val dx = c.positionChange().x
                            moved += abs(dx)
                            if (!held && moved > 3 * density) {
                                deck.grab()
                                held = true
                            }
                            if (held && dx != 0f) {
                                val perPixel = deck.sampleRate * (1 + deck.tempo) / (PACE * density * settings.waveZoom)
                                travelled -= dx * perPixel
                                deck.drag(c.uptimeMillis * 1_000_000L, travelled)
                                c.consume()
                            }
                        }
                    } finally {
                        if (held) deck.letGo()
                    }
                }
            },
    ) {
        val now = console.clock.longValue
        tiles.painted.intValue
        deck.waveTick
        tiles.wave = deck.wave
        tiles.height = size.height.toInt().coerceIn(8, 320)
        val f = console.frame
        val rate = deck.sampleRate.toDouble()
        val pps = PACE * density * settings.waveZoom / (1 + deck.tempo)
        val perColumn = pps / Wave.RATE
        val pos = if (deck.loaded) f.heard(deck.index, now) / rate else 0.0
        val x0 = size.width / 2
        fun x(seconds: Double) = (x0 + (seconds - pos) * pps).toFloat()
        val from = pos - x0 / pps
        val to = pos + x0 / pps
        val base = if (stand == Stand.Bottom) size.height else if (stand == Stand.Top) 0f else size.height / 2
        val canvas = drawContext.canvas.nativeCanvas

        if (deck.hasLoop) {
            val a = x(f.loopIn(deck.index) / rate)
            val b = x(f.loopOut(deck.index) / rate)
            if (b > 0 && a < size.width) {
                drawRect(ink.main.copy(alpha = if (deck.looping) 0.24f else 0.09f), Offset(a, 0f), Size(b - a, size.height))
                val edge = if (deck.looping) ink.main else Ink.faint
                drawLine(edge, Offset(a, 0f), Offset(a, size.height), 1.5.dp.toPx())
                drawLine(edge, Offset(b, 0f), Offset(b, size.height), 1.5.dp.toPx())
            }
        }

        // The finest level that does not have to be squeezed.
        var level = -2
        while (level < 5 && perColumn * (if (level >= 0) (1 shl level).toFloat() else 1f / (1 shl -level)) < 0.7f) level++
        tiles.level = level
        val span = Tiles.columnsPerTile(level)
        val firstTile = floor(max(0.0, from) * Wave.RATE / span).toInt()
        val lastTile = floor(max(0.0, to) * Wave.RATE / span).toInt()
        for (i in firstTile..lastTile) {
            val b = tiles.get(i) ?: continue
            val left = x(i.toDouble() * span / Wave.RATE)
            rect.set(left, 0f, left + span * perColumn, size.height)
            canvas.drawBitmap(b, null, rect, image)
        }
        // Have the next one ready before it scrolls in.
        tiles.get(lastTile + 1)

        deck.grid?.let { g ->
            val b0 = ceil(g.beatAt(max(from, -20.0) * rate)).toLong()
            val b1 = floor(g.beatAt(to * rate)).toLong()
            val every = if (b1 - b0 > 72) 4 else 1
            for (b in b0..b1) {
                if (b.mod(every) != 0) continue
                val bar = b.mod(4) == 0
                val phrase = b.mod(16) == 0
                val bx = x(g.frameAt(b.toDouble()) / rate)
                val reach = if (bar) size.height else 9.dp.toPx()
                val end = if (stand == Stand.Bottom) base - reach else if (stand == Stand.Top) base + reach else base
                if (stand == Stand.Middle) {
                    val half = if (bar) size.height / 2 else 5.dp.toPx()
                    drawLine(Ink.text.copy(alpha = if (bar) 0.34f else 0.6f), Offset(bx, base - half), Offset(bx, base + half), if (phrase) 2.dp.toPx() else 1.dp.toPx())
                } else {
                    drawLine(Ink.text.copy(alpha = if (bar) 0.34f else 0.7f), Offset(bx, base), Offset(bx, end), if (phrase) 2.dp.toPx() else 1.dp.toPx())
                }
            }
        }

        flag.typeface = faces.semibold
        flag.textSize = 11.dp.toPx()
        val tab = 15.dp.toPx()
        val ty = if (stand == Stand.Top) size.height - tab else 0f
        val cue = x(f.cue(deck.index) / rate)
        if (deck.loaded && cue > -tab && cue < size.width + tab) {
            val tri = 6.dp.toPx()
            val y = if (stand == Stand.Top) size.height else 0f
            val s = if (stand == Stand.Top) -1 else 1
            cuePath.reset()
            cuePath.moveTo(cue - tri, y)
            cuePath.lineTo(cue + tri, y)
            cuePath.lineTo(cue, y + s * tri * 1.4f)
            cuePath.close()
            drawPath(cuePath, Ink.warn)
        }
        for (i in 0 until Deck.CUES) {
            val c = deck.cues[i] ?: continue
            val cx = x(c.frame / rate)
            if (cx < -tab || cx > size.width + tab) continue
            drawLine(CUES[i], Offset(cx, 0f), Offset(cx, size.height), 2.dp.toPx())
            drawRect(CUES[i], Offset(cx, ty), Size(tab, tab))
            flag.color = Ink.lacquer.toArgb()
            canvas.drawText(DIGIT[i], cx + tab / 2, ty + tab / 2 - (flag.ascent() + flag.descent()) / 2, flag)
        }

        if (deck.stage == Stage.Decoding && f.total(deck.index) > 0) {
            val ready = x(f.ready(deck.index) / rate)
            if (ready < size.width) drawRect(Ink.panel, Offset(max(0f, ready), 0f), Size(size.width - max(0f, ready), size.height), alpha = 0.6f)
        }
    }
}

private val DIGIT = Array(8) { "${it + 1}" }

/** The fixed line both waveforms cross. */
fun DrawScope.playhead() {
    val x = size.width / 2
    drawLine(Ink.lacquer, Offset(x, 0f), Offset(x, size.height), 5.dp.toPx(), alpha = 0.7f)
    drawLine(Ink.text, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
}

/** The whole track at a glance. Tap or drag to go somewhere. */
@Composable
fun Overview(deck: Deck, modifier: Modifier = Modifier) = BoxWithConstraints(modifier) {
    val room = constraints
    val app = LocalApp.current
    val console = app.console
    val ink = DECKS[deck.index]
    val density = LocalDensity.current
    val w = room.maxWidth.coerceIn(1, 1600)
    val h = room.maxHeight.coerceIn(1, 200)
    var picture by remember(deck) { mutableStateOf<Bitmap?>(null) }
    val current by rememberUpdatedState(deck.waveTick)
    LaunchedEffect(deck, deck.wave, w, h) {
        val wave = deck.wave
        if (wave == null) {
            picture = null
            return@LaunchedEffect
        }
        val colours = WaveInk(ink)
        var seen = -1
        while (true) {
            if (seen != current) {
                seen = current
                picture = withContext(painter) { overview(wave, w, h, colours, wave.columns, estimate(deck, wave)) }
            }
            if (wave.complete) break
            delay(140)
        }
    }
    val description = tr(R.string.overview_of, deck.letter)
    val image = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    val rect = remember { RectF() }
    Canvas(
        Modifier
            .fillMaxSize()
            .semantics { contentDescription = description }
            .pointerInput(deck) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!deck.loaded) return@awaitEachGesture
                    down.consume()
                    fun go(x: Float) {
                        val total = console.frame.total(deck.index)
                        val at = (x / size.width).coerceIn(0f, 0.999f) * total
                        val maxFrame = (console.frame.ready(deck.index) - deck.sampleRate).coerceAtLeast(0.0)
                        deck.seek(min(at, maxFrame), keepPhase = deck.playing && deck.quantize, bars = true)
                    }
                    go(down.position.x)
                    var last = 0L
                    while (true) {
                        val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        if (abs(c.position.x - down.position.x) > 6 * density.density && c.uptimeMillis - last > 60) {
                            last = c.uptimeMillis
                            go(c.position.x)
                        }
                        c.consume()
                    }
                }
            },
    ) {
        val now = console.clock.longValue
        val f = console.frame
        drawRect(Ink.well)
        picture?.let {
            rect.set(0f, 0f, size.width, size.height)
            drawContext.canvas.nativeCanvas.drawBitmap(it, null, rect, image)
        }
        val total = f.total(deck.index)
        if (!deck.loaded || total <= 0) return@Canvas
        fun x(frame: Double) = (frame / total * size.width).toFloat()
        val px = x(f.heard(deck.index, now)).coerceIn(0f, size.width)
        drawRect(Ink.well, size = Size(px, size.height), alpha = 0.62f)
        if (deck.hasLoop) drawRect(ink.main, Offset(x(f.loopIn(deck.index)), 0f), Size(max(2f, x(f.loopOut(deck.index)) - x(f.loopIn(deck.index))), size.height), alpha = 0.4f)
        val g = deck.grid
        if (g != null) {
            // Structure: a taller step where the track carries more energy.
            val s = deck.sections
            for (i in s.indices) {
                val a = x(g.frameAt(s[i].beat)).coerceAtLeast(0f)
                val b = if (i + 1 < s.size) x(g.frameAt(s[i + 1].beat)) else size.width
                val t = 1.dp.toPx() + s[i].energy * 2.dp.toPx()
                drawRect(Ink.text.copy(alpha = 0.25f + 0.6f * s[i].energy), Offset(a, size.height - t), Size((b - a - 1.dp.toPx()).coerceAtLeast(1f), t))
            }
        }
        for (i in 0 until Deck.CUES) deck.cues[i]?.let { drawRect(CUES[i], Offset(x(it.frame) - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height * 0.55f)) }
        drawRect(Ink.text, Offset(px - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
        if (deck.ending && (now / 400_000_000L) % 2 == 0L) drawRect(Ink.red, Offset(px, size.height - 2.dp.toPx()), Size(size.width - px, 2.dp.toPx()))
        if (f.has(deck.index, EngineFrame.DECODING)) drawRect(Ink.soft, Offset(0f, 0f), Size(x(f.ready(deck.index)), 1.dp.toPx()))
    }
}

private fun estimate(deck: Deck, wave: Wave): Int {
    val ms = deck.track?.durationMs ?: 0
    return if (wave.complete) wave.columns else max(wave.columns, (ms * Wave.RATE / 1000).toInt())
}

private fun overview(wave: Wave, w: Int, h: Int, ink: WaveInk, have: Int, total: Int): Bitmap {
    val px = IntArray(w * h)
    if (total > 0) for (x in 0 until w) {
        val a = (x.toLong() * total / w).toInt()
        val b = ((x + 1L) * total / w).toInt().coerceAtLeast(a + 1)
        if (a >= have) break
        var l = 0f
        var m = 0f
        var g = 0f
        for (c in a until min(b, have)) {
            l += wave.bytes[c * 3].toInt() and 0xff
            m += wave.bytes[c * 3 + 1].toInt() and 0xff
            g += wave.bytes[c * 3 + 2].toInt() and 0xff
        }
        val n = (min(b, have) - a) * 255f
        column(px, w, h, x, (l / n * 1.12f).coerceAtMost(1f), m / n, g / n, ink, Stand.Bottom)
    }
    return bitmap(px, w, h)
}

/** Row thumbnail from the 120 columns stored with each track. */
@Composable
fun MiniWave(bytes: ByteArray?, modifier: Modifier = Modifier, tint: Color = Ink.soft) = Canvas(modifier) {
    val b = bytes ?: return@Canvas
    val n = b.size / 3
    if (n == 0) return@Canvas
    val w = size.width / n
    for (i in 0 until n) {
        val low = (b[i * 3].toInt() and 0xff) / 255f
        val mid = (b[i * 3 + 1].toInt() and 0xff) / 255f
        val h = max(low, mid * 0.8f) * size.height
        drawRect(tint, Offset(i * w, size.height - h), Size(max(1f, w - 0.5f), h), alpha = 0.35f + 0.65f * low)
    }
}

/** Two (or more) waveforms sharing one playhead. */
@Composable
fun Console.shown(): List<Deck> = listOf(decks[left], decks[right])
