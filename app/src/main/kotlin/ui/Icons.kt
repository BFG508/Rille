package app.rille.dj.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One icon family: 24-unit grid, 2-unit strokes, square-cut ends like the grooves in the mark. */
class Glyph(val strokes: String = "", val fills: String = "")

object Icons {
    val play = Glyph(fills = "M7,4.5L20,12L7,19.5Z")
    val pause = Glyph(fills = "M6,5H10V19H6ZM14,5H18V19H14Z")
    val library = Glyph("M4,5V19M8.5,5V19M12.2,5.6L16.6,18.6M19.8,4.6L20,19")
    val search = Glyph("M10.5,4.5A6,6 0 1 1 10.5,16.5A6,6 0 1 1 10.5,4.5M15,15L20.5,20.5")
    val close = Glyph("M5.5,5.5L18.5,18.5M18.5,5.5L5.5,18.5")
    val back = Glyph("M14.5,5L7.5,12L14.5,19")
    val down = Glyph("M5,9L12,16L19,9")
    val up = Glyph("M5,15L12,8L19,15")
    val more = Glyph(fills = "M10.3,5a1.7,1.7 0 1 0 3.4,0a1.7,1.7 0 1 0 -3.4,0M10.3,12a1.7,1.7 0 1 0 3.4,0a1.7,1.7 0 1 0 -3.4,0M10.3,19a1.7,1.7 0 1 0 3.4,0a1.7,1.7 0 1 0 -3.4,0")
    val plus = Glyph("M12,4.5V19.5M4.5,12H19.5")
    val minus = Glyph("M4.5,12H19.5")
    val check = Glyph("M4.5,12.5L10,18L19.5,7")
    val sliders = Glyph("M4,7H9M14,7H20M4,17H7M12,17H20M11.5,4.5V9.5M9.5,14.5V19.5")
    val record = Glyph("M12,4A8,8 0 1 1 12,20A8,8 0 1 1 12,4", "M8.4,12a3.6,3.6 0 1 0 7.2,0a3.6,3.6 0 1 0 -7.2,0")
    val stop = Glyph(fills = "M6,6H18V18H6Z")
    val mic = Glyph("M9,6A3,3 0 0 1 15,6V11A3,3 0 0 1 9,11ZM5.5,11A6.5,6.5 0 0 0 18.5,11M12,17.5V21")
    val phones = Glyph("M4.5,15V12A7.5,7.5 0 0 1 19.5,12V15M5.5,14H8V20H5.5ZM16,14H18.5V20H16Z")
    val folder = Glyph("M3.5,6H9.5L11.5,8.5H20.5V18.5H3.5Z")
    val list = Glyph("M8.5,6H20.5M8.5,12H20.5M8.5,18H20.5M3.5,6H5.5M3.5,12H5.5M3.5,18H5.5")
    val clock = Glyph("M12,4A8,8 0 1 1 12,20A8,8 0 1 1 12,4M12,7.5V12L15.5,14")
    val queue = Glyph("M4,6H20M4,11H20M4,16H11", "M14.5,13.5L21,17.5L14.5,21.5Z")
    val cloud = Glyph("M7.5,18.5A4,4 0 0 1 7,10.5A5.5,5.5 0 0 1 17.6,11.2A3.8,3.8 0 0 1 17,18.5Z")
    val disc = Glyph("M12,3.5A8.5,8.5 0 1 1 12,20.5A8.5,8.5 0 1 1 12,3.5M12,9A3,3 0 1 1 12,15A3,3 0 1 1 12,9")
    val wave = Glyph("M3.5,10V14M7,6V18M10.5,9V15M14,4V20M17.5,8V16M21,10.5V13.5")
    val sort = Glyph("M7,5V19M3.5,15.5L7,19L10.5,15.5M14,6H20.5M14,11H18.5M14,16H16.5")
    val edit = Glyph("M5,19L5.8,15.2L16,5L19,8L8.8,18.2ZM13.5,7.5L16.5,10.5")
    val trash = Glyph("M4.5,7H19.5M9.5,7V4.5H14.5V7M6.5,7L7.4,19.5H16.6L17.5,7M10.5,10.5V16M13.5,10.5V16")
    val share = Glyph("M12,15V4M8,7.5L12,3.5L16,7.5M7,11H5V20H19V11H17")
    val gear = Glyph("M12,8.8A3.2,3.2 0 1 1 12,15.2A3.2,3.2 0 1 1 12,8.8M12,3V6M12,18V21M3,12H6M18,12H21M5.6,5.6L7.7,7.7M16.3,16.3L18.4,18.4M18.4,5.6L16.3,7.7M7.7,16.3L5.6,18.4")
    val mix = Glyph("M3.5,6.5C10.5,6.5 13.5,17.5 20.5,17.5M3.5,17.5C10.5,17.5 13.5,6.5 20.5,6.5")
    val fits = Glyph("M9,6.5A5.5,5.5 0 1 1 9,17.5A5.5,5.5 0 1 1 9,6.5M15,6.5A5.5,5.5 0 1 1 15,17.5A5.5,5.5 0 1 1 15,6.5")
    val flag = Glyph("M6,20.5V4.5H18L15,9L18,13.5H6")
    val echo = Glyph("M5.5,9.5V14.5M9.5,7C11.5,10 11.5,14 9.5,17M14,4.5C17.5,9 17.5,15 14,19.5")
    val pads = Glyph("M4.5,4.5H10V10H4.5ZM14,4.5H19.5V10H14ZM4.5,14H10V19.5H4.5ZM14,14H19.5V19.5H14Z")
    val piano = Glyph("M3.5,5.5H20.5V18.5H3.5ZM9.2,12.5V18.5M14.8,12.5V18.5", "M7.6,5.5H10.8V13H7.6ZM13.2,5.5H16.4V13H13.2Z")
    val midi = Glyph("M4.5,5.5H19.5V18.5H4.5ZM9.5,5.5V13M14.5,5.5V13M9.5,13V18.5M14.5,13V18.5", "M8,5.5H11V12.5H8ZM13,5.5H16V12.5H13Z")
    val info = Glyph("M12,4A8,8 0 1 1 12,20A8,8 0 1 1 12,4M12,11V16.5M12,7.3V9")
    val loop = Glyph("M7,7.5H16.5A4,4 0 0 1 20.5,11.5V12.5A4,4 0 0 1 16.5,16.5H7.5A4,4 0 0 1 3.5,12.5V11.5M10,4.5L7,7.5L10,10.5")
    val star = Glyph("M12,4L14.4,9.3L20.2,9.9L15.9,13.8L17.1,19.5L12,16.6L6.9,19.5L8.1,13.8L3.8,9.9L9.6,9.3Z")
    val starred = Glyph(fills = "M12,3L14.8,8.9L21.3,9.6L16.5,14L17.8,20.4L12,17.1L6.2,20.4L7.5,14L2.7,9.6L9.2,8.9Z")
    val eject = Glyph("M5,19H19", "M12,4.5L19.5,14.5H4.5Z")
    val skipNext = Glyph("M18.5,5V19", "M5,5L16,12L5,19Z")
    val grip = Glyph("M5,8.5H19M5,15.5H19")
    val shuffle = Glyph("M3.5,7H8L16,17H20.5M3.5,17H8L16,7H20.5M17.5,4L20.5,7L17.5,10M17.5,14L20.5,17L17.5,20")
}

@Composable
fun Icon(glyph: Glyph, label: String?, modifier: Modifier = Modifier, tint: Color = Ink.text, size: Dp = 22.dp) {
    val stroke = remember(glyph) { if (glyph.strokes.isEmpty()) null else PathParser().parsePathString(glyph.strokes).toPath(Path()) }
    val fill = remember(glyph) { if (glyph.fills.isEmpty()) null else PathParser().parsePathString(glyph.fills).toPath(Path()) }
    Canvas(modifier.size(size).then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)) {
        scale(this.size.minDimension / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) {
            fill?.let { drawPath(it, tint) }
            stroke?.let { drawPath(it, tint, style = Stroke(2f, cap = StrokeCap.Butt, join = StrokeJoin.Miter)) }
        }
    }
}
