package app.rille.dj.ui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withRotation
import app.rille.dj.R
import app.rille.dj.audio.Deck
import app.rille.dj.audio.Stage
import app.rille.dj.data.Grid
import app.rille.dj.data.Wave
import app.rille.dj.data.rememberArt
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val OUTER = 0.985f
private const val INNER = 0.40f
private const val LABEL = 0.375f

/** How a track is laid out on its record: one turn per bar, running in from the edge. */
class Groove(val grid: Grid?, val sampleRate: Int, val frames: Double) {
    private val turnFrames = sampleRate * 1.8  // without a grid, 33⅓ rpm
    private val first = grid?.let { floor(it.beatAt(0.0) / 4) } ?: 0.0
    val turns = max(1.0, if (grid != null) ceil(grid.beatAt(frames) / 4) - first else ceil(frames / turnFrames))

    fun turnAt(frame: Double) = if (grid != null) grid.beatAt(frame) / 4 - first else frame / turnFrames
    fun frameAt(turn: Double) = if (grid != null) grid.frameAt((turn + first) * 4) else turn * turnFrames
}

/** Angle and distance of every pixel of a record. The slow half of engraving, and the same for every track. */
private class Polar(val size: Int) {
    val phase = FloatArray(size * size)
    val radius = FloatArray(size * size)

    init {
        val c = size / 2f
        for (y in 0 until size) {
            val dy = y + 0.5f - c
            for (x in 0 until size) {
                val dx = x + 0.5f - c
                // Anticlockwise from the needle at the top: that is the way the groove passes under it.
                val p = atan2(-dx, -dy) / (2 * PI.toFloat())
                phase[y * size + x] = if (p < 0) p + 1f else p
                radius[y * size + x] = sqrt(dx * dx + dy * dy)
            }
        }
    }

    companion object {
        private var last: java.lang.ref.SoftReference<Polar>? = null

        @Synchronized
        fun of(size: Int): Polar = last?.get()?.takeIf { it.size == size } ?: Polar(size).also { last = java.lang.ref.SoftReference(it) }
    }
}

/**
 * Cuts the track into a record. Every pixel looks up its own moment in the music, so what shows is the
 * real groove: kicks line up as spokes when the grid is right, breaks leave quiet bands.
 */
private fun engrave(size: Int, wave: Wave, have: Int, groove: Groove, ink: DeckInk): Bitmap {
    val px = IntArray(size * size)
    val c = size / 2f
    val rOut = c * OUTER
    val rIn = c * INNER
    val pitch = (rOut - rIn) / groove.turns
    val bytes = wave.bytes
    val perFrame = Wave.RATE.toDouble() / groove.sampleRate
    val main = ink.main.toArgb()
    val mr = main shr 16 and 255
    val mg = main shr 8 and 255
    val mb = main and 255
    val curve = FloatArray(256) { (it / 255f).pow(2.4f) }
    val soft = FloatArray(256) { (it / 255f).pow(1.7f) }
    val f0 = groove.frameAt(0.0)
    val f1 = groove.frameAt(1.0) - f0
    val steady = groove.grid?.steady ?: true
    val polar = Polar.of(size)
    for (y in 0 until size) {
        for (x in 0 until size) {
            val r = polar.radius[y * size + x]
            if (r > rOut + 1 || r < rIn - 1) continue
            val phase = polar.phase[y * size + x]
            val t = (rOut - r) / pitch
            val lap = floor(t - phase)
            val turn = lap + phase
            val frame = if (steady) f0 + turn * f1 else groove.frameAt(turn)
            val exact = frame * perFrame
            val col = exact.toInt()
            var low = 0f
            var mid = 0f
            var high = 0f
            if (turn >= 0 && col in 0 until have - 1) {
                val i = col * 3
                val u = (exact - col).toFloat()
                val v = 1 - u
                low = curve[bytes[i].toInt() and 255] * v + curve[bytes[i + 3].toInt() and 255] * u
                mid = soft[bytes[i + 1].toInt() and 255] * v + soft[bytes[i + 4].toInt() and 255] * u
                high = soft[bytes[i + 2].toInt() and 255] * v + soft[bytes[i + 5].toInt() and 255] * u
            }
            // Walls between grooves, once they are wide enough to be seen.
            val wall = if (pitch > 2.6) 0.62f + 0.38f * sin(PI.toFloat() * (t - phase - lap).toFloat()) else 1f
            val k = (low * 0.86f + mid * 0.20f).coerceAtMost(1f) * wall
            val w = high * 0.30f * wall
            val br = 31 + (mr - 31) * k + 255 * w
            val bg = 31 + (mg - 31) * k + 255 * w
            val bb = 34 + (mb - 34) * k + 255 * w
            val alpha = min((rOut + 0.5f - r).coerceIn(0f, 1f), (r - rIn + 0.5f).coerceIn(0f, 1f))
            val a = (alpha * 255).toInt()
            px[y * size + x] = (a shl 24) or (min(255, bb.toInt()) * a / 255 shl 16) or (min(255, bg.toInt()) * a / 255 shl 8) or (min(255, br.toInt()) * a / 255)
        }
    }
    return createBitmap(size, size).apply { copyPixelsFromBuffer(java.nio.IntBuffer.wrap(px)) }
}

@Composable
fun Platter(deck: Deck, modifier: Modifier = Modifier, onLoad: () -> Unit) = BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
    val app = LocalApp.current
    val console = app.console
    val ink = DECKS[deck.index]
    val pixels = min(constraints.maxWidth, constraints.maxHeight).coerceIn(64, 720)
    var disc by remember(deck) { mutableStateOf<Bitmap?>(null) }
    val tick by rememberUpdatedState(deck.waveTick)
    val art by rememberArt(app.artwork, deck.track, 320)
    val groove = remember(deck, deck.grid, deck.wave, deck.stage == Stage.Ready) {
        val wave = deck.wave
        val frames = if (wave == null) 0.0 else if (wave.complete) wave.columns.toDouble() / Wave.RATE * deck.sampleRate else (deck.track?.durationMs ?: 0) / 1000.0 * deck.sampleRate
        Groove(deck.grid, deck.sampleRate, max(frames, deck.sampleRate * 4.0))
    }
    LaunchedEffect(groove, pixels) {
        val wave = deck.wave
        if (wave == null) {
            disc = null
            return@LaunchedEffect
        }
        var seen = -1
        while (true) {
            if (seen != tick) {
                seen = tick
                disc = withContext(Dispatchers.Default) { engrave(pixels, wave, wave.columns, groove, ink) }
            }
            if (wave.complete) break
            delay(600)
        }
    }

    val image = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    val label = remember(art) {
        art?.asAndroidBitmap()?.let { b -> Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) } to b.width }
    }
    val matrix = remember { Matrix() }
    val needlePath = remember { Path() }
    val description = tr(if (deck.loaded) R.string.platter_of else R.string.load_track, deck.letter)
    val load by rememberUpdatedState(onLoad)
    Canvas(
        Modifier
            .fillMaxSize()
            .semantics {
                contentDescription = description
                if (!deck.loaded && deck.stage != Stage.Fetching) onClick { load(); true }
            }
            .pointerInput(deck) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val centre = Offset(size.width / 2f, size.height / 2f)
                    val radius = min(size.width, size.height) / 2f
                    val touchDist = (down.position - centre).getDistance()
                    if (touchDist > radius * 1.04f) return@awaitEachGesture
                    down.consume()
                    if (!deck.loaded) {
                        // An empty platter is one big load button: fire only on clean tap release.
                        val up = waitForUpOrCancellation()
                        if (up != null && deck.stage != Stage.Fetching) load()
                        return@awaitEachGesture
                    }
                    fun angle(p: Offset) = atan2(p.y - centre.y, p.x - centre.x)
                    // Outer edge nudges tempo when enabled; center label scratches.
                    val bends = app.settings.platterBends && deck.playing && touchDist > radius * 0.68f
                    var last = angle(down.position)
                    var turned = 0.0
                    var lastMoveMs = down.uptimeMillis
                    if (!bends) deck.grab()
                    try {
                        while (true) {
                            val event = if (bends) withTimeoutOrNull(60) { awaitPointerEvent() } else awaitPointerEvent()
                            if (event == null) {
                                if (bends) deck.bend(0f)
                                continue
                            }
                            val c = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
                            val before = turned
                            val at = console.frame.position(deck.index)
                            fun step(p: Offset, time: Long) {
                                // Near the spindle a tiny slip would be a huge angle.
                                if ((p - centre).getDistance() < radius * 0.09f) return
                                val a = angle(p)
                                var d = a - last
                                if (d > PI) d -= 2 * PI.toFloat() else if (d < -PI) d += 2 * PI.toFloat()
                                last = a
                                turned += d / (2 * PI)
                                lastMoveMs = time
                                if (!bends) deck.drag(time * 1_000_000L, turned * groovePerTurn(deck, at))
                            }
                            for (h in c.historical) step(h.position, h.uptimeMillis)
                            step(c.position, c.uptimeMillis)
                            if (bends) {
                                val delta = turned - before
                                deck.bend(if (c.uptimeMillis - lastMoveMs > 80) 0f else (delta * 1.6).toFloat().coerceIn(-0.12f, 0.12f))
                            }
                            c.consume()
                        }
                    } finally {
                        if (bends) deck.bend(0f) else deck.letGo()
                    }
                }
            },
    ) {
        val now = console.clock.longValue
        val r = min(size.width, size.height) / 2
        val c = center
        val canvas = drawContext.canvas.nativeCanvas
        drawCircle(Ink.panel, r * OUTER, c)
        val pos = if (deck.loaded) console.frame.heard(deck.index, now) else 0.0
        val turn = if (deck.loaded) groove.turnAt(pos) else 0.0
        val degrees = ((turn - floor(turn)) * 360).toFloat()
        disc?.let {
            canvas.withRotation(degrees, c.x, c.y) {
                val s = r * 2 / it.width
                matrix.setScale(s, s)
                matrix.postTranslate(c.x - r, c.y - r)
                drawBitmap(it, matrix, image)
            }
        }
        val pitch = r * (OUTER - INNER) / groove.turns
        if (deck.loaded) {
            for (i in 0 until Deck.CUES) {
                val q = deck.cues[i] ?: continue
                val t = groove.turnAt(q.frame)
                val a = (-(t - turn) * 2 * PI - PI / 2)
                val rr = (r * OUTER - pitch * t).toFloat()
                if (rr < r * INNER) continue
                val p = c + Offset(cos(a).toFloat() * rr, sin(a).toFloat() * rr)
                drawCircle(Ink.lacquer, 5.dp.toPx(), p)
                drawCircle(CUES[i], 3.6.dp.toPx(), p)
            }
        }

        // Label, turning with the record. The mark shows the first beat of the bar.
        val lr = r * LABEL
        canvas.withRotation(degrees, c.x, c.y) {
            val pic = label
            if (pic != null) {
                val s = lr * 2 / pic.second
                matrix.setScale(s, s)
                matrix.postTranslate(c.x - lr, c.y - lr)
                pic.first.shader.setLocalMatrix(matrix)
                drawCircle(c.x, c.y, lr, pic.first)
                drawLine(Ink.text, c + Offset(0f, -lr), c + Offset(0f, -lr * 0.74f), 3.dp.toPx())
            } else {
                drawCircle(if (deck.loaded) ink.main else Ink.raised, lr, c)
                drawLine(if (deck.loaded) ink.on else Ink.faint, c + Offset(0f, -lr), c + Offset(0f, -lr * 0.42f), 3.dp.toPx())
                drawCircle(if (deck.loaded) ink.on else Ink.faint, lr * 0.42f, c, style = Stroke(1.dp.toPx()), alpha = 0.5f)
            }
        }
        drawCircle(Ink.lacquer, max(3.dp.toPx(), r * 0.035f), c)

        if (deck.loaded) {
            // Needle: a fixed arm at the top whose tip walks inwards as the track goes by.
            val tip = (r * OUTER - pitch * turn).toFloat().coerceIn(r * INNER, r * OUTER)
            val top = c.y - r * OUTER
            drawLine(Ink.lacquer, Offset(c.x, top), Offset(c.x, c.y - tip), 5.dp.toPx(), alpha = 0.7f)
            drawLine(Ink.text, Offset(c.x, top), Offset(c.x, c.y - tip), 2.dp.toPx())
            drawCircle(Ink.text, 3.5.dp.toPx(), Offset(c.x, c.y - tip))
            val w = 6.dp.toPx()
            needlePath.reset()
            needlePath.moveTo(c.x - w, top - 1)
            needlePath.lineTo(c.x + w, top - 1)
            needlePath.lineTo(c.x, top + w * 1.3f)
            needlePath.close()
            drawPath(needlePath, Ink.text)
            if (deck.scratching) drawCircle(ink.main, r * OUTER, c, style = Stroke(2.dp.toPx()))
        }
    }
}

private fun groovePerTurn(deck: Deck, frame: Double) = deck.grid?.let { it.framesPerBeat(frame) * 4 } ?: (deck.sampleRate * 1.8)
