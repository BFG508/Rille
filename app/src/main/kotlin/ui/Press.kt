package app.rille.dj.ui

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Pressed, hovered and focused states for everything clickable. Immediate: no ripple to wait for. */
object PressTint : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = Node(interactionSource)
    override fun equals(other: Any?) = other === this
    override fun hashCode() = 7

    private class Node(private val source: InteractionSource) : Modifier.Node(), DrawModifierNode {
        private var pressed = 0
        private var hovered = 0
        private var focused = 0

        override fun onAttach() {
            coroutineScope.launch {
                source.interactions.collect { i ->
                    when (i) {
                        is PressInteraction.Press -> pressed++
                        is PressInteraction.Release, is PressInteraction.Cancel -> pressed = (pressed - 1).coerceAtLeast(0)
                        is HoverInteraction.Enter -> hovered++
                        is HoverInteraction.Exit -> hovered = (hovered - 1).coerceAtLeast(0)
                        is FocusInteraction.Focus -> focused++
                        is FocusInteraction.Unfocus -> focused = (focused - 1).coerceAtLeast(0)
                    }
                    invalidateDraw()
                }
            }
        }

        override fun onDetach() {
            pressed = 0
            hovered = 0
            focused = 0
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            if (pressed > 0) drawRect(Ink.text, alpha = 0.12f) else if (hovered > 0) drawRect(Ink.text, alpha = 0.05f)
            if (focused > 0) drawRect(Ink.text, style = Stroke(2.dp.toPx()))
        }
    }
}
