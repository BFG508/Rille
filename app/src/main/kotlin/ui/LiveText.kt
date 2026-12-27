package app.rille.dj.ui

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import kotlin.math.abs

/** Characters for one line, reused every frame so ticking clocks never allocate. */
class Digits {
    val chars = CharArray(32)
    var length = 0
        private set

    fun clear() = apply { length = 0 }
    fun put(c: Char) = apply { if (length < chars.size) chars[length++] = c }

    fun put(value: Long, width: Int = 1): Digits {
        var v = abs(value)
        var n = 1L
        var digits = 1
        while (v / n >= 10) {
            n *= 10
            digits++
        }
        repeat(width - digits) { put('0') }
        while (n > 0) {
            put('0' + (v / n).toInt())
            v %= n
            n /= 10
        }
        return this
    }

    fun put(value: Double, decimals: Int): Digits {
        var scale = 1L
        repeat(decimals) { scale *= 10 }
        val r = Math.round(abs(value) * scale)
        put(r / scale)
        if (decimals > 0) put('.').put(r % scale, decimals)
        return this
    }

    /** m:ss.d, or h:mm:ss from an hour on. */
    fun time(seconds: Double, tenths: Boolean): Digits {
        val t = Math.floor(abs(seconds) * 10 + 1e-6).toLong()
        val s = t / 10
        if (s >= 3600) {
            put(s / 3600).put(':').put(s / 60 % 60, 2).put(':').put(s % 60, 2)
        } else {
            put(s / 60).put(':').put(s % 60, 2)
            if (tenths) put('.').put(t % 10)
        }
        return this
    }
}

/** Text that changes every frame: painted in the draw phase, without recomposing or measuring. */
@Composable
fun LiveText(modifier: Modifier, size: TextUnit, color: () -> Color, align: Paint.Align = Paint.Align.LEFT, build: Digits.() -> Unit) {
    val faces = LocalFaces.current
    val clock = LocalApp.current.console.clock
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { typeface = faces.semibold } }
    val digits = remember { Digits() }
    val resolvedAlign = when {
        !rtl -> align
        align == Paint.Align.LEFT -> Paint.Align.RIGHT
        align == Paint.Align.RIGHT -> Paint.Align.LEFT
        else -> align
    }
    Canvas(modifier) {
        clock.longValue
        digits.clear().build()
        paint.textSize = size.toPx()
        paint.textAlign = resolvedAlign
        paint.color = color().toArgb()
        line(digits, paint, resolvedAlign)
    }
}

private fun DrawScope.line(d: Digits, paint: Paint, align: Paint.Align) {
    // Shrink rather than cut when the slot is narrower than the text.
    val w = paint.measureText(d.chars, 0, d.length)
    if (w > size.width && w > 0) paint.textSize *= size.width / w
    val x = when (align) {
        Paint.Align.LEFT -> 0f
        Paint.Align.CENTER -> size.width / 2
        Paint.Align.RIGHT -> size.width
    }
    val y = size.height / 2 - (paint.ascent() + paint.descent()) / 2
    drawContext.canvas.nativeCanvas.drawText(d.chars, 0, d.length, x, y, paint)
}
