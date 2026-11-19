package com.example.tuio.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Icone di Kumo: forme piene e arrotondate con sfumature vivaci e un riflesso lucido (stile
 * "microfono / graffetta / silenzioso"). Disegnate in vettoriale: nitide a qualsiasi dimensione.
 * Si mostrano con [KumoIcon] (NON con Icon, che le ricolorerebbe di un solo colore).
 */
object KumoIcons {
    // ------------------------------------------------------------------ Tavolozza delle sfumature
    private fun grad(vararg c: Long) = Brush.linearGradient(c.map { Color(it) }, Offset(0f, 0f), Offset(24f, 24f))
    // Toni sobri e professionali: blu notte, blu acciaio, verde petrolio, indaco. Il rosso (smorzato)
    // solo per le azioni che cancellano o bloccano; l'oro (attenuato) solo per "importante".
    private val Teal = grad(0xFF4FA9A6, 0xFF24618F)       // verde petrolio → blu
    private val Sunset = grad(0xFF6C9CC8, 0xFF2B4A7E)     // blu acciaio → blu notte
    private val Violet = grad(0xFF7D8BC9, 0xFF3A4885)     // indaco
    private val Red = grad(0xFFC9706B, 0xFF94403F)        // rosso mattone
    private val Gold = grad(0xFFDCC07A, 0xFFB08A3E)       // oro antico
    private val Blue = grad(0xFF5E9AD1, 0xFF274F8A)       // blu
    private val Pink = grad(0xFF8C9AB3, 0xFF4B5873)       // grigio ardesia
    private val White = SolidColor(Color.White)
    private val Gloss = SolidColor(Color.White.copy(alpha = 0.18f))
    private val Ink = SolidColor(Color(0xFF6B3A00))

    val Mic: ImageVector by lazy {
        icon("Mic") {
            fill(Teal) { roundRect(8.5f, 2f, 7f, 12f, 3.5f) }
            fill(Gloss) { roundRect(9.8f, 3.3f, 1.9f, 6f, 0.95f) }
            line(Teal, 2f) { moveTo(5.5f, 11f); arcTo(6.5f, 6.5f, 0f, false, false, 18.5f, 11f) }
            line(Teal, 2f) { moveTo(12f, 17.6f); lineTo(12f, 21f) }
            line(Teal, 2f) { moveTo(8.6f, 21.3f); lineTo(15.4f, 21.3f) }
        }
    }

    val Attach: ImageVector by lazy {
        icon("Attach") {
            line(Sunset, 2.3f) {
                moveTo(15.6f, 7f); lineTo(8.6f, 14f)
                arcToRelative(2f, 2f, 0f, false, false, 2.83f, 2.83f)
                lineTo(18.6f, 9.6f)
                arcToRelative(4f, 4f, 0f, false, false, -5.66f, -5.66f)
                lineTo(5.6f, 11.3f)
                arcToRelative(6f, 6f, 0f, false, false, 8.49f, 8.49f)
                lineTo(20f, 13.9f)
            }
        }
    }

    /** Aeroplanino di carta bianco (sul pulsante tondo sfumato di invio). */
    val SendPlane: ImageVector by lazy {
        icon("Send") {
            fill(White) { moveTo(3f, 11.2f); lineTo(21f, 3.2f); lineTo(15.4f, 20.8f); lineTo(11.6f, 13.2f); close() }
            line(SolidColor(Color(0xFF2E7CF6).copy(alpha = 0.55f)), 1.3f) { moveTo(11.6f, 13.2f); lineTo(21f, 3.2f) }
        }
    }

    /** Microfono bianco (sul pulsante tondo sfumato, campo di testo vuoto). */
    val MicWhite: ImageVector by lazy {
        icon("MicWhite") {
            fill(White) { roundRect(8.8f, 3f, 6.4f, 11f, 3.2f) }
            line(White, 2f) { moveTo(6f, 11f); arcTo(6f, 6f, 0f, false, false, 18f, 11f) }
            line(White, 2f) { moveTo(12f, 17f); lineTo(12f, 20.5f) }
        }
    }

    val Emoji: ImageVector by lazy {
        icon("Emoji") {
            fill(Gold) { circle(12f, 12f, 9.5f) }
            fill(Gloss) { circle(8.6f, 7.4f, 2.4f) }
            fill(Ink) { circle(9f, 10.2f, 1.3f) }
            fill(Ink) { circle(15f, 10.2f, 1.3f) }
            line(Ink, 1.8f) { moveTo(8f, 14.2f); quadTo(12f, 18.4f, 16f, 14.2f) }
        }
    }

    val Keyboard: ImageVector by lazy {
        icon("Keyboard") {
            fill(Violet) { roundRect(2f, 6f, 20f, 12.5f, 3f) }
            listOf(5.5f, 9f, 12.5f, 16f).forEach { x -> fill(White) { roundRect(x, 8.6f, 2.4f, 2f, 0.6f) } }
            listOf(7.2f, 10.7f, 14.2f).forEach { x -> fill(White) { roundRect(x, 11.6f, 2.4f, 2f, 0.6f) } }
            fill(White) { roundRect(7.5f, 14.8f, 9f, 1.8f, 0.9f) }
        }
    }

    val Camera: ImageVector by lazy {
        icon("Camera") {
            fill(Violet) { roundRect(8f, 4f, 8f, 4.5f, 1.6f) }
            fill(Violet) { roundRect(2.5f, 7f, 19f, 13.5f, 3.6f) }
            fill(Gloss) { roundRect(4f, 8.3f, 6f, 1.6f, 0.8f) }
            fill(White) { circle(12f, 13.6f, 4.4f) }
            fill(Blue) { circle(12f, 13.6f, 2.8f) }
            fill(White) { circle(18.2f, 10.2f, 0.95f) }
        }
    }

    val Gallery: ImageVector by lazy {
        icon("Gallery") {
            fill(Violet) { roundRect(2.5f, 3.5f, 19f, 17f, 4f) }
            fill(Teal) { moveTo(4.6f, 18.4f); lineTo(9.8f, 11f); lineTo(13.4f, 15.4f); lineTo(15.6f, 12.6f); lineTo(19.4f, 18.4f); close() }
            fill(White) { circle(16.2f, 8.4f, 1.9f) }
        }
    }

    val Video: ImageVector by lazy {
        icon("Video") {
            fill(Red) { roundRect(2.5f, 6.2f, 13.2f, 11.6f, 3.2f) }
            fill(Gloss) { roundRect(4f, 7.6f, 5f, 1.6f, 0.8f) }
            fill(Red) { moveTo(16.6f, 10.4f); lineTo(21.5f, 7.6f); lineTo(21.5f, 16.4f); lineTo(16.6f, 13.6f); close() }
        }
    }

    val Document: ImageVector by lazy {
        icon("Document") {
            fill(Blue) {
                moveTo(6.5f, 2.5f); lineTo(14f, 2.5f); lineTo(19.5f, 8f); lineTo(19.5f, 19.5f)
                arcToRelative(2f, 2f, 0f, false, true, -2f, 2f); lineTo(6.5f, 21.5f)
                arcToRelative(2f, 2f, 0f, false, true, -2f, -2f); lineTo(4.5f, 4.5f)
                arcToRelative(2f, 2f, 0f, false, true, 2f, -2f); close()
            }
            fill(SolidColor(Color.White.copy(alpha = 0.55f))) { moveTo(14f, 2.5f); lineTo(14f, 8f); lineTo(19.5f, 8f); close() }
            line(White, 1.5f) { moveTo(7.8f, 12.5f); lineTo(16f, 12.5f) }
            line(White, 1.5f) { moveTo(7.8f, 15.6f); lineTo(16f, 15.6f) }
            line(White, 1.5f) { moveTo(7.8f, 18.4f); lineTo(12.5f, 18.4f) }
        }
    }

    val Search: ImageVector by lazy {
        icon("Search") {
            fill(SolidColor(Color(0xFF4FC3FF).copy(alpha = 0.18f))) { circle(10.5f, 10.5f, 6.4f) }
            line(Blue, 2.6f) { circle(10.5f, 10.5f, 6.4f) }
            fill(Gloss) { circle(8.4f, 8.2f, 1.6f) }
            line(Violet, 3.3f) { moveTo(15.6f, 15.6f); lineTo(20.6f, 20.6f) }
        }
    }

    val Lock: ImageVector by lazy {
        icon("Lock") {
            line(Teal, 2.3f) { moveTo(8f, 10.5f); lineTo(8f, 7.5f); arcTo(4f, 4f, 0f, false, true, 16f, 7.5f); lineTo(16f, 10.5f) }
            fill(Teal) { roundRect(4.5f, 10f, 15f, 11.5f, 3.2f) }
            fill(Gloss) { roundRect(6f, 11.3f, 5f, 1.5f, 0.75f) }
            fill(White) { circle(12f, 15.2f, 1.6f) }
            line(White, 1.5f) { moveTo(12f, 15.4f); lineTo(12f, 18.3f) }
        }
    }

    private fun ImageVector.Builder.bell(brush: Brush) {
        fill(brush) {
            moveTo(12f, 3f); arcTo(6f, 6f, 0f, false, true, 18f, 9f); lineTo(18f, 13.4f); lineTo(19.9f, 16.6f)
            lineTo(4.1f, 16.6f); lineTo(6f, 13.4f); lineTo(6f, 9f); arcTo(6f, 6f, 0f, false, true, 12f, 3f); close()
        }
        fill(brush) { circle(12f, 18.8f, 1.9f) }
        fill(Gloss) { roundRect(8f, 6f, 1.8f, 5f, 0.9f) }
    }

    val Bell: ImageVector by lazy { icon("Bell") { bell(Gold) } }

    val Mute: ImageVector by lazy {
        icon("Mute") {
            bell(Pink)
            line(SolidColor(Color(0xFF1B1F2A)), 4.2f) { moveTo(4f, 3.6f); lineTo(20f, 20.4f) }
            line(Red, 2.4f) { moveTo(4f, 3.6f); lineTo(20f, 20.4f) }
        }
    }

    val Timer: ImageVector by lazy {
        icon("Timer") {
            line(Violet, 2f) { moveTo(10f, 2.6f); lineTo(14f, 2.6f) }
            fill(Violet) { circle(12f, 13.4f, 8.2f) }
            fill(Gloss) { circle(8.8f, 9.6f, 2f) }
            line(White, 2f) { moveTo(12f, 13.4f); lineTo(12f, 8.6f) }
            line(White, 2f) { moveTo(12f, 13.4f); lineTo(15.2f, 15.4f) }
        }
    }

    val ViewOnce: ImageVector by lazy {
        icon("ViewOnce") {
            fill(Sunset) { circle(12f, 12f, 9.5f) }
            fill(Gloss) { circle(8.6f, 7.6f, 2.2f) }
            line(White, 2.2f) { moveTo(10.4f, 8.8f); lineTo(12.6f, 7.4f); lineTo(12.6f, 16.6f) }
            line(White, 2f) { moveTo(10f, 16.6f); lineTo(15f, 16.6f) }
        }
    }

    val Poll: ImageVector by lazy {
        icon("Poll") {
            fill(Teal) { roundRect(3.5f, 11.5f, 4.6f, 9f, 1.8f) }
            fill(Sunset) { roundRect(9.7f, 4f, 4.6f, 16.5f, 1.8f) }
            fill(Violet) { roundRect(15.9f, 8f, 4.6f, 12.5f, 1.8f) }
        }
    }

    val Reply: ImageVector by lazy {
        icon("Reply") {
            line(Teal, 2.5f) { moveTo(10f, 5.5f); lineTo(4f, 11.5f); lineTo(10f, 17.5f) }
            line(Teal, 2.5f) { moveTo(4.6f, 11.5f); lineTo(14f, 11.5f); arcTo(6f, 6f, 0f, false, true, 20f, 17.5f); lineTo(20f, 19f) }
        }
    }

    val Forward: ImageVector by lazy {
        icon("Forward") {
            line(Teal, 2.5f) { moveTo(14f, 5.5f); lineTo(20f, 11.5f); lineTo(14f, 17.5f) }
            line(Teal, 2.5f) { moveTo(19.4f, 11.5f); lineTo(10f, 11.5f); arcTo(6f, 6f, 0f, false, false, 4f, 17.5f); lineTo(4f, 19f) }
        }
    }

    private fun PathBuilder.star() {
        moveTo(12f, 2.6f); lineTo(14.8f, 8.6f); lineTo(21.3f, 9.4f); lineTo(16.5f, 13.9f); lineTo(17.8f, 20.4f)
        lineTo(12f, 17.2f); lineTo(6.2f, 20.4f); lineTo(7.5f, 13.9f); lineTo(2.7f, 9.4f); lineTo(9.2f, 8.6f); close()
    }

    val Star: ImageVector by lazy {
        icon("Star") {
            fill(Gold) { star() }
            fill(Gloss) { moveTo(12f, 5f); lineTo(13.4f, 8.6f); lineTo(10.6f, 8.6f); close() }
        }
    }

    val StarOutline: ImageVector by lazy { icon("StarOutline") { line(Gold, 1.8f) { star() } } }

    val Pin: ImageVector by lazy {
        icon("Pin") {
            line(SolidColor(Color(0xFF9AA4B2)), 1.8f) { moveTo(12f, 14f); lineTo(12f, 21.2f) }
            fill(Red) { moveTo(8.6f, 3f); lineTo(15.4f, 3f); lineTo(14.2f, 8.8f); lineTo(17.8f, 12.4f); lineTo(17.8f, 14.4f); lineTo(6.2f, 14.4f); lineTo(6.2f, 12.4f); lineTo(9.8f, 8.8f); close() }
            fill(Gloss) { roundRect(10.2f, 4.2f, 1.4f, 4f, 0.7f) }
        }
    }

    val Edit: ImageVector by lazy {
        icon("Edit") {
            fill(Sunset) {
                moveTo(4f, 20f); lineTo(4.9f, 16f); lineTo(15.6f, 5.3f)
                arcToRelative(2f, 2f, 0f, false, true, 2.83f, 0f); lineTo(18.7f, 5.6f)
                arcToRelative(2f, 2f, 0f, false, true, 0f, 2.83f); lineTo(8f, 19.1f); close()
            }
            fill(SolidColor(Color(0xFF1E2F55))) { moveTo(4f, 20f); lineTo(4.6f, 17.3f); lineTo(6.7f, 19.4f); close() }
        }
    }

    val Delete: ImageVector by lazy {
        icon("Delete") {
            line(Red, 2.2f) { moveTo(4f, 6.4f); lineTo(20f, 6.4f) }
            line(Red, 2f) { moveTo(9f, 6.2f); lineTo(9f, 4.6f); arcTo(1.6f, 1.6f, 0f, false, true, 10.6f, 3f); lineTo(13.4f, 3f); arcTo(1.6f, 1.6f, 0f, false, true, 15f, 4.6f); lineTo(15f, 6.2f) }
            fill(Red) { moveTo(6f, 8.4f); lineTo(18f, 8.4f); lineTo(17f, 19.4f); arcToRelative(2f, 2f, 0f, false, true, -2f, 1.8f); lineTo(9f, 21.2f); arcToRelative(2f, 2f, 0f, false, true, -2f, -1.8f); close() }
            line(White, 1.4f) { moveTo(10f, 11.4f); lineTo(10.3f, 18f) }
            line(White, 1.4f) { moveTo(14f, 11.4f); lineTo(13.7f, 18f) }
        }
    }

    val Info: ImageVector by lazy {
        icon("Info") {
            fill(Blue) { circle(12f, 12f, 9.5f) }
            fill(Gloss) { circle(8.6f, 7.6f, 2.2f) }
            fill(White) { circle(12f, 7.6f, 1.4f) }
            line(White, 2.3f) { moveTo(12f, 11f); lineTo(12f, 17f) }
        }
    }

    private fun ImageVector.Builder.person(brush: Brush, cx: Float, top: Float, scale: Float) {
        fill(brush) { circle(cx, top + 4f * scale, 4f * scale) }
        fill(brush) {
            moveTo(cx - 8f * scale, top + 16.6f * scale)
            arcTo(8f * scale, 7f * scale, 0f, false, true, cx + 8f * scale, top + 16.6f * scale); close()
        }
    }

    val Person: ImageVector by lazy { icon("Person") { person(Blue, 12f, 3.5f, 1f) } }

    val Group: ImageVector by lazy {
        icon("Group") {
            person(Violet, 16.5f, 4f, 0.8f)
            person(Teal, 9.5f, 5f, 0.95f)
        }
    }

    private fun ImageVector.Builder.plusBadge() {
        fill(White) { circle(18.5f, 18.5f, 5f) }
        fill(Sunset) { circle(18.5f, 18.5f, 4.1f) }
        line(White, 1.8f) { moveTo(18.5f, 16.3f); lineTo(18.5f, 20.7f) }
        line(White, 1.8f) { moveTo(16.3f, 18.5f); lineTo(20.7f, 18.5f) }
    }

    val PersonAdd: ImageVector by lazy { icon("PersonAdd") { person(Blue, 10.5f, 3f, 0.95f); plusBadge() } }
    val GroupAdd: ImageVector by lazy { icon("GroupAdd") { person(Violet, 15f, 3f, 0.75f); person(Teal, 8.5f, 4f, 0.9f); plusBadge() } }

    val Archive: ImageVector by lazy {
        icon("Archive") {
            fill(Gold) { roundRect(2.8f, 4f, 18.4f, 5f, 1.6f) }
            fill(Gold) { moveTo(4.4f, 10f); lineTo(19.6f, 10f); lineTo(19.6f, 18f); arcToRelative(2.5f, 2.5f, 0f, false, true, -2.5f, 2.5f); lineTo(6.9f, 20.5f); arcToRelative(2.5f, 2.5f, 0f, false, true, -2.5f, -2.5f); close() }
            line(White, 1.8f) { moveTo(10f, 13.6f); lineTo(14f, 13.6f) }
        }
    }

    val Block: ImageVector by lazy {
        icon("Block") {
            line(Red, 2.6f) { circle(12f, 12f, 8.6f) }
            line(Red, 2.6f) { moveTo(6f, 6f); lineTo(18f, 18f) }
        }
    }

    val Check: ImageVector by lazy {
        icon("Check") {
            fill(Teal) { circle(12f, 12f, 9.5f) }
            fill(Gloss) { circle(8.6f, 7.6f, 2.2f) }
            line(White, 2.4f) { moveTo(7.5f, 12.5f); lineTo(10.6f, 15.6f); lineTo(16.6f, 9.2f) }
        }
    }

    val Select: ImageVector by lazy {
        icon("Select") {
            fill(Violet) { roundRect(3f, 3f, 18f, 18f, 4.5f) }
            fill(Gloss) { roundRect(5f, 5f, 5f, 1.6f, 0.8f) }
            line(White, 2.4f) { moveTo(7.5f, 12.4f); lineTo(10.6f, 15.5f); lineTo(16.6f, 9f) }
        }
    }

    val Sparkles: ImageVector by lazy {
        icon("Sparkles") {
            fill(Sunset) { moveTo(10f, 3f); quadTo(11f, 9f, 17f, 10f); quadTo(11f, 11f, 10f, 17f); quadTo(9f, 11f, 3f, 10f); quadTo(9f, 9f, 10f, 3f); close() }
            fill(Gold) { moveTo(18f, 13f); quadTo(18.5f, 16.5f, 22f, 17f); quadTo(18.5f, 17.5f, 18f, 21f); quadTo(17.5f, 17.5f, 14f, 17f); quadTo(17.5f, 16.5f, 18f, 13f); close() }
        }
    }

    val Exit: ImageVector by lazy {
        icon("Exit") {
            fill(Red) { roundRect(3.5f, 3f, 10f, 18f, 2.5f) }
            fill(White) { circle(10.8f, 12f, 1f) }
            line(Red, 2.3f) { moveTo(13f, 12f); lineTo(21f, 12f) }
            line(Red, 2.3f) { moveTo(18f, 9f); lineTo(21f, 12f); lineTo(18f, 15f) }
        }
    }

    val Palette: ImageVector by lazy {
        icon("Palette") {
            fill(Sunset) {
                moveTo(12f, 2.5f); arcTo(9.5f, 9.5f, 0f, false, false, 12f, 21.5f)
                arcToRelative(1.8f, 1.8f, 0f, false, false, 1.6f, -2.6f)
                arcToRelative(1.8f, 1.8f, 0f, false, true, 1.6f, -2.6f); lineTo(17f, 16.3f)
                arcTo(4.5f, 4.5f, 0f, false, false, 21.5f, 11.8f); arcTo(9.5f, 9.5f, 0f, false, false, 12f, 2.5f); close()
            }
            fill(White) { circle(7.5f, 11f, 1.5f) }
            fill(White) { circle(10f, 7f, 1.5f) }
            fill(White) { circle(14.6f, 7f, 1.5f) }
            fill(White) { circle(17.2f, 10.6f, 1.4f) }
        }
    }

    val Settings: ImageVector by lazy {
        icon("Settings") {
            repeat(8) { i ->
                group(rotate = i * 45f, pivotX = 12f, pivotY = 12f) { fill(Violet) { roundRect(10.3f, 1.8f, 3.4f, 4.6f, 1.2f) } }
            }
            fill(Violet) { circle(12f, 12f, 7.2f) }
            fill(Gloss) { circle(9.4f, 8.8f, 1.8f) }
            fill(White) { circle(12f, 12f, 2.9f) }
        }
    }

    val Book: ImageVector by lazy {
        icon("Book") {
            fill(Blue) { moveTo(2.5f, 5f); quadTo(7f, 3.4f, 11.3f, 5.6f); lineTo(11.3f, 20f); quadTo(7f, 17.8f, 2.5f, 19.4f); close() }
            fill(Teal) { moveTo(21.5f, 5f); quadTo(17f, 3.4f, 12.7f, 5.6f); lineTo(12.7f, 20f); quadTo(17f, 17.8f, 21.5f, 19.4f); close() }
            line(White, 1.2f) { moveTo(4.8f, 9f); quadTo(7f, 8.3f, 9.2f, 9.2f) }
            line(White, 1.2f) { moveTo(14.8f, 9.2f); quadTo(17f, 8.3f, 19.2f, 9f) }
        }
    }

    /** Fulmine bianco (modalità Veloce, sui pulsanti colorati). */
    val BoltWhite: ImageVector by lazy {
        icon("Bolt") { fill(White) { moveTo(13.5f, 2f); lineTo(4.5f, 13.5f); lineTo(11f, 13.5f); lineTo(9.8f, 22f); lineTo(19.5f, 9.8f); lineTo(12.8f, 9.8f); close() } }
    }

    /** Cipolla stilizzata bianca (Tor, modalità Invisibile, sui pulsanti colorati). */
    val OnionWhite: ImageVector by lazy {
        icon("Onion") {
            line(White, 1.8f) { moveTo(12f, 3f); quadTo(11f, 5f, 12f, 6.5f) }
            line(White, 1.8f) {
                moveTo(12f, 6.5f); curveTo(5.5f, 9f, 4.5f, 16f, 8f, 19.5f); quadTo(12f, 22f, 16f, 19.5f); curveTo(19.5f, 16f, 18.5f, 9f, 12f, 6.5f); close()
            }
            line(White, 1.5f) { moveTo(12f, 9.5f); curveTo(8.5f, 11.5f, 8.5f, 16.5f, 12f, 19f); curveTo(15.5f, 16.5f, 15.5f, 11.5f, 12f, 9.5f); close() }
            fill(White) { circle(12f, 15f, 1.6f) }
        }
    }

    val Copy: ImageVector by lazy {
        icon("Copy") {
            fill(Violet) { roundRect(3f, 3f, 12.5f, 14f, 3f) }
            fill(Blue) { roundRect(8.5f, 7f, 12.5f, 14f, 3f) }
            fill(Gloss) { roundRect(10f, 8.4f, 4f, 1.4f, 0.7f) }
            line(White, 1.4f) { moveTo(11.5f, 12.5f); lineTo(18f, 12.5f) }
            line(White, 1.4f) { moveTo(11.5f, 15.5f); lineTo(18f, 15.5f) }
        }
    }

    val Download: ImageVector by lazy {
        icon("Download") {
            fill(Teal) { circle(12f, 12f, 9.5f) }
            line(White, 2.3f) { moveTo(12f, 6.8f); lineTo(12f, 15f) }
            line(White, 2.3f) { moveTo(8.5f, 11.8f); lineTo(12f, 15.3f); lineTo(15.5f, 11.8f) }
            line(White, 2f) { moveTo(8f, 17.6f); lineTo(16f, 17.6f) }
        }
    }

    /** Spunte dei messaggi: in coda (orologio), inviato, consegnato, letto (blu). */
    private val TickGray = SolidColor(Color(0xFF9AA7B4))
    private val TickBlue = grad(0xFF6BB8F0, 0xFF3A78C9)

    val TickQueued: ImageVector by lazy {
        icon("TickQueued") {
            line(TickGray, 1.8f) { circle(12f, 12f, 7.5f) }
            line(TickGray, 1.8f) { moveTo(12f, 8f); lineTo(12f, 12.4f); lineTo(14.8f, 14f) }
        }
    }
    val TickSent: ImageVector by lazy { icon("TickSent") { line(TickGray, 2.4f) { moveTo(5f, 12.6f); lineTo(9.6f, 17f); lineTo(19f, 7.4f) } } }
    val TickDelivered: ImageVector by lazy { doubleTick("TickDelivered", TickGray) }
    val TickRead: ImageVector by lazy { doubleTick("TickRead", TickBlue) }

    private fun doubleTick(name: String, brush: Brush) = icon(name) {
        line(brush, 2.3f) { moveTo(1.8f, 12.8f); lineTo(6.2f, 17f); lineTo(15.4f, 7.4f) }
        line(brush, 2.3f) { moveTo(10.6f, 16f); lineTo(11.6f, 17f); lineTo(20.8f, 7.4f) }
    }

    /** Pulsante tondo principale (invio, nuovo contatto): sfumatura blu petrolio → blu notte. */
    val ActionGradient: Brush = Brush.linearGradient(listOf(Color(0xFF2E7FA8), Color(0xFF1E3F73)))

    // ------------------------------------------------------------------ Costruzione

    private fun icon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply(block).build()

    private fun ImageVector.Builder.fill(brush: Brush, p: PathBuilder.() -> Unit) = path(fill = brush, pathBuilder = p)

    private fun ImageVector.Builder.line(brush: Brush, width: Float, p: PathBuilder.() -> Unit) = path(
        fill = null, stroke = brush, strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = p,
    )

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcToRelative(r, r, 0f, true, true, 2 * r, 0f)
        arcToRelative(r, r, 0f, true, true, -2 * r, 0f)
        close()
    }

    private fun PathBuilder.roundRect(x: Float, y: Float, w: Float, h: Float, r: Float) {
        moveTo(x + r, y)
        lineTo(x + w - r, y); arcTo(r, r, 0f, false, true, x + w, y + r)
        lineTo(x + w, y + h - r); arcTo(r, r, 0f, false, true, x + w - r, y + h)
        lineTo(x + r, y + h); arcTo(r, r, 0f, false, true, x, y + h - r)
        lineTo(x, y + r); arcTo(r, r, 0f, false, true, x + r, y)
        close()
    }

    /**
     * Icona da affiancare a una voce di menu che inizia con un'emoji (es. "🔕 Silenzia"): l'emoji
     * viene sostituita da questa icona. null = nessuna corrispondenza (si lascia il testo com'è).
     */
    fun forEmoji(emoji: String): ImageVector? = when (emoji.trimEnd('️')) {
        "👤" -> Person
        "👥" -> Group
        "🗄", "📤" -> Archive
        "🚫" -> Block
        "✅" -> Check
        "🧹" -> Sparkles
        "🗑" -> Delete
        "📷" -> Camera
        "🎥" -> Video
        "🖼" -> Gallery
        "📄" -> Document
        "📌" -> Pin
        "🔐" -> Lock
        "☑" -> Select
        "⏱" -> Timer
        "🔕" -> Mute
        "🔔" -> Bell
        "👁" -> ViewOnce
        "🔍" -> Search
        "⭐" -> Star
        "ℹ" -> Info
        "🚪" -> Exit
        "📊" -> Poll
        "🎨" -> Palette
        "📋" -> Copy
        "↩" -> Reply
        "📖" -> Book
        else -> null
    }
}

/** Anteprima (solo Android Studio) di tutte le icone. */
@androidx.compose.ui.tooling.preview.Preview(widthDp = 560, heightDp = 260, backgroundColor = 0xFF0B141A, showBackground = true)
@Composable
private fun KumoIconsPreview() {
    val all = with(KumoIcons) {
        listOf(
            Mic, Attach, Mute, Emoji, Keyboard, Camera, Gallery, Video, Document, Search, Lock, Bell, Timer, ViewOnce,
            Poll, Reply, Forward, Star, StarOutline, Pin, Edit, Delete, Info, Person, Group, PersonAdd, GroupAdd,
            Archive, Block, Check, Select, Sparkles, Exit, Palette, Settings, Book, Download, TickQueued, TickSent, TickDelivered, TickRead,
        )
    }
    Column {
        all.chunked(12).forEach { row ->
            Row { row.forEach { KumoIcon(it, null, 40.dp, Modifier.padding(5.dp)) } }
        }
        Box(
            Modifier.padding(5.dp).size(56.dp).clip(CircleShape).background(KumoIcons.ActionGradient),
            contentAlignment = Alignment.Center,
        ) { KumoIcon(KumoIcons.SendPlane, null, 26.dp) }
    }
}

/**
 * Voce di menu con icona di Kumo. Se [icon] è null e il testo inizia con un'emoji conosciuta
 * (es. "🔕 Silenzia"), l'emoji diventa l'icona.
 */
@Composable
fun KumoMenuItem(label: String, onClick: () -> Unit, icon: ImageVector? = null, color: Color = Color.Unspecified) {
    val (auto, text) = splitMenuLabel(label)
    val ic = icon ?: auto
    androidx.compose.material3.DropdownMenuItem(
        text = { androidx.compose.material3.Text(text, color = color) },
        leadingIcon = ic?.let { { KumoIcon(it, null, 22.dp) } },
        onClick = onClick,
    )
}

/** Testo di un pulsante con l'emoji iniziale trasformata in icona di Kumo (se conosciuta). */
@Composable
fun KumoLabel(label: String, color: Color = Color.Unspecified) {
    val (icon, text) = splitMenuLabel(label)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            KumoIcon(icon, null, 20.dp)
            androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
        }
        androidx.compose.material3.Text(text, color = color)
    }
}

/** Mostra un'icona di Kumo con i suoi colori (sfumature comprese). */
@Composable
fun KumoIcon(icon: ImageVector, contentDescription: String?, size: Dp = 24.dp, modifier: Modifier = Modifier) {
    Image(rememberVectorPainter(icon), contentDescription = contentDescription, modifier = modifier.size(size))
}

/**
 * Separa l'emoji iniziale di una voce (es. "🔕 Silenzia notifiche") e la trasforma in icona.
 * Restituisce l'icona (o null) e il testo senza emoji.
 */
fun splitMenuLabel(label: String): Pair<ImageVector?, String> {
    val space = label.indexOf(' ')
    if (space <= 0 || space > 4) return null to label
    val icon = KumoIcons.forEmoji(label.substring(0, space)) ?: return null to label
    return icon to label.substring(space).trimStart()
}
