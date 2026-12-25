package app.rille.dj.ui

import android.graphics.Typeface
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.content.res.ResourcesCompat
import app.rille.dj.R
import app.rille.dj.RilleApp

/** Lacquer, ink and one colour per deck. Colour always means a deck or a state, never decoration. */
object Ink {
    val lacquer = Color(0xFF141416)
    val well = Color(0xFF0D0D0F)
    val panel = Color(0xFF1D1D20)
    val raised = Color(0xFF29292E)
    val pressed = Color(0xFF3A3A41)
    val line = Color(0xFF303036)
    val text = Color(0xFFF0ECE4)
    val soft = Color(0xFFB3AFA7)
    val faint = Color(0xFF8C8983)
    val red = Color(0xFFFF4D4D)
    val go = Color(0xFF4CCB74)
    val warn = Color(0xFFF2B630)
}

/** A deck's colour in the strengths the interface needs. */
@Immutable
class DeckInk(val main: Color, val deep: Color, val dim: Color, val on: Color)

val DECKS = listOf(
    DeckInk(Color(0xFFFF6A3D), Color(0xFFB53A14), Color(0xFF45241A), Color(0xFF1C0A04)),
    DeckInk(Color(0xFF5CC8E8), Color(0xFF1F7C9C), Color(0xFF1C3740), Color(0xFF04141A)),
    DeckInk(Color(0xFFF2B630), Color(0xFFA87408), Color(0xFF423417), Color(0xFF1A1202)),
    DeckInk(Color(0xFF55CB90), Color(0xFF1F7F52), Color(0xFF1C3A2C), Color(0xFF04160D)),
)

val CUES = listOf(
    Color(0xFFFF6A3D), Color(0xFFF2B630), Color(0xFF9BD14B), Color(0xFF47C9A2), Color(0xFF5CC8E8), Color(0xFF8C9BFF), Color(0xFFD884F0), Color(0xFFFF7FA8),
)

val Face = FontFamily(
    Font(R.font.rille_regular, FontWeight.Normal),
    Font(R.font.rille_medium, FontWeight.Medium),
    Font(R.font.rille_semibold, FontWeight.SemiBold),
    Font(R.font.rille_bold, FontWeight.Bold),
)

object Type {
    private fun style(size: Int, weight: FontWeight, line: Float = 1.25f) =
        TextStyle(color = Ink.text, fontFamily = Face, fontSize = size.sp, fontWeight = weight, lineHeight = line.em)

    val display = style(30, FontWeight.SemiBold, 1.1f)
    val title = style(21, FontWeight.SemiBold, 1.2f)
    val heading = style(17, FontWeight.SemiBold)
    val body = style(15, FontWeight.Normal, 1.4f)
    val strong = style(15, FontWeight.SemiBold)
    val label = style(13, FontWeight.Medium)
    val small = style(12, FontWeight.Medium)
    val tiny = style(11, FontWeight.Medium, 1.1f)
}

@Composable
fun Label(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = Type.body,
    color: Color = style.color,
    size: TextUnit = TextUnit.Unspecified,
    align: TextAlign = TextAlign.Unspecified,
    lines: Int = 1,
) = BasicText(
    text, modifier, style.merge(TextStyle(color = color, fontSize = size, textAlign = align)), overflow = TextOverflow.Ellipsis, maxLines = lines,
    softWrap = lines > 1,
)

/** A one-word label that shrinks before it is cut. For keys, where the word matters more than its size. */
@Composable
fun Snug(text: String, modifier: Modifier = Modifier, style: TextStyle = Type.strong, color: Color = style.color) = BasicText(
    text, modifier, style.merge(TextStyle(color = color, textAlign = TextAlign.Center)), maxLines = 1, softWrap = false,
    autoSize = TextAutoSize.StepBased(8.sp, style.fontSize, 0.5.sp),
)

/** The interface speaks Spanish on every phone, dates included. */
val SPANISH = java.util.Locale.forLanguageTag("es-ES")

@Composable
fun tr(id: Int) = stringResource(id)

@Composable
fun tr(id: Int, vararg args: Any) = stringResource(id, *args)

/** Typefaces for text painted straight onto the canvas every frame. */
class Faces(val medium: Typeface, val semibold: Typeface)

val LocalApp = staticCompositionLocalOf<RilleApp> { error("no app") }
val LocalFaces = staticCompositionLocalOf<Faces> { error("no faces") }

@Composable
fun RilleTheme(app: RilleApp, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val faces = androidx.compose.runtime.remember {
        Faces(ResourcesCompat.getFont(context, R.font.rille_medium) ?: Typeface.DEFAULT, ResourcesCompat.getFont(context, R.font.rille_semibold) ?: Typeface.DEFAULT_BOLD)
    }
    val d = LocalDensity.current
    // Large text is honoured up to where a deck still fits on a phone.
    val density = Density(d.density, d.fontScale.coerceIn(0.85f, 1.3f))
    CompositionLocalProvider(LocalApp provides app, LocalFaces provides faces, LocalDensity provides density) { SheetHost(content) }
}
