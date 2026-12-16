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
 * Kumo icons: line icons, rounded stroke and a single light color (understated, professional
 * style, like the selection bar). Drawn as vectors: sharp at any size. Only exceptions: the read
 * ticks (blue, they carry meaning) and the white icons on colored round buttons (send,
 * microphone, mode).
 * Shown with [KumoIcon].
 */
object KumoIcons {
    // ------------------------------------------------------------------ Colori
    private val Mono = SolidColor(Color(0xFFE9EDEF))
    private val White = SolidColor(Color.White)
    private const val W = 1.8f   // stroke width

    val Mic: ImageVector by lazy {
        icon("Mic") {
            line { roundRect(9f, 3f, 6f, 11f, 3f) }
            line { moveTo(5.5f, 11f); arcTo(6.5f, 6.5f, 0f, false, false, 18.5f, 11f) }
            line { moveTo(12f, 17.5f); lineTo(12f, 21f) }
        }
    }

    val Attach: ImageVector by lazy {
        icon("Attach") {
            line {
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

    /** White paper plane (on the gradient round send button). */
    val SendPlane: ImageVector by lazy {
        icon("Send") {
            fill(White) { moveTo(3f, 11.2f); lineTo(21f, 3.2f); lineTo(15.4f, 20.8f); lineTo(11.6f, 13.2f); close() }
            path(fill = null, stroke = SolidColor(Color(0xFF2E7CF6).copy(alpha = 0.55f)), strokeLineWidth = 1.3f) {
                moveTo(11.6f, 13.2f); lineTo(21f, 3.2f)
            }
        }
    }

    /** Paper plane outline, same line style as the menu icons (scheduled message: send now). */
    val Send: ImageVector by lazy {
        icon("SendLine") {
            line { moveTo(3.5f, 11.2f); lineTo(20.5f, 3.5f); lineTo(15.2f, 20.5f); lineTo(11.6f, 12.6f); close() }
            line { moveTo(11.6f, 12.6f); lineTo(20.5f, 3.5f) }
        }
    }

    /** White microphone (on the gradient round button, empty text field). */
    val MicWhite: ImageVector by lazy {
        icon("MicWhite") {
            fill(White) { roundRect(8.8f, 3f, 6.4f, 11f, 3.2f) }
            line(White, 2f) { moveTo(6f, 11f); arcTo(6f, 6f, 0f, false, false, 18f, 11f) }
            line(White, 2f) { moveTo(12f, 17f); lineTo(12f, 20.5f) }
        }
    }

    val Emoji: ImageVector by lazy {
        icon("Emoji") {
            line { circle(12f, 12f, 9f) }
            fill(Mono) { circle(9f, 10f, 1.15f) }
            fill(Mono) { circle(15f, 10f, 1.15f) }
            line { moveTo(8.2f, 14f); quadTo(12f, 17.8f, 15.8f, 14f) }
        }
    }

    val Keyboard: ImageVector by lazy {
        icon("Keyboard") {
            line { roundRect(2.5f, 6f, 19f, 12.5f, 2.5f) }
            listOf(6.5f, 10f, 13.5f, 17f).forEach { x -> fill(Mono) { circle(x, 9.8f, 0.9f) } }
            listOf(8.2f, 11.8f, 15.4f).forEach { x -> fill(Mono) { circle(x, 12.6f, 0.9f) } }
            line { moveTo(8.5f, 15.6f); lineTo(15.5f, 15.6f) }
        }
    }

    val Camera: ImageVector by lazy {
        icon("Camera") {
            line {
                moveTo(5f, 7f); lineTo(8.3f, 7f); lineTo(9.8f, 4.6f); lineTo(14.2f, 4.6f); lineTo(15.7f, 7f); lineTo(19f, 7f)
                arcTo(2.5f, 2.5f, 0f, false, true, 21.5f, 9.5f); lineTo(21.5f, 17.5f)
                arcTo(2.5f, 2.5f, 0f, false, true, 19f, 20f); lineTo(5f, 20f)
                arcTo(2.5f, 2.5f, 0f, false, true, 2.5f, 17.5f); lineTo(2.5f, 9.5f)
                arcTo(2.5f, 2.5f, 0f, false, true, 5f, 7f); close()
            }
            line { circle(12f, 13.3f, 3.6f) }
        }
    }

    val Gallery: ImageVector by lazy {
        icon("Gallery") {
            line { roundRect(3f, 4f, 18f, 16f, 3f) }
            line { moveTo(3.5f, 17.5f); lineTo(9f, 12f); lineTo(13f, 16f); lineTo(15.5f, 13.5f); lineTo(20.5f, 18.5f) }
            line { circle(15.5f, 8.7f, 1.6f) }
        }
    }

    val Video: ImageVector by lazy {
        icon("Video") {
            line { roundRect(2.5f, 6.5f, 13f, 11f, 2.5f) }
            line { moveTo(15.5f, 10.5f); lineTo(21f, 7.5f); lineTo(21f, 16.5f); lineTo(15.5f, 13.5f) }
        }
    }

    /** Crossed-out video camera (video call: my camera is off). */
    val VideoOff: ImageVector by lazy {
        icon("VideoOff") {
            line { roundRect(2.5f, 6.5f, 13f, 11f, 2.5f) }
            line { moveTo(15.5f, 10.5f); lineTo(21f, 7.5f); lineTo(21f, 16.5f); lineTo(15.5f, 13.5f) }
            line { moveTo(3f, 3.5f); lineTo(20f, 20.5f) }
        }
    }

    /** Two turning arrows (video call: switch between front and back camera). */
    val CameraSwitch: ImageVector by lazy {
        icon("CameraSwitch") {
            line { moveTo(19f, 10f); arcTo(7.2f, 7.2f, 0f, false, false, 5.6f, 8.4f) }
            line { moveTo(19.4f, 5.6f); lineTo(19f, 10f); lineTo(14.8f, 9.2f) }
            line { moveTo(5f, 14f); arcTo(7.2f, 7.2f, 0f, false, false, 18.4f, 15.6f) }
            line { moveTo(4.6f, 18.4f); lineTo(5f, 14f); lineTo(9.2f, 14.8f) }
        }
    }

    val Document: ImageVector by lazy {
        icon("Document") {
            line {
                moveTo(14f, 2.8f); lineTo(7f, 2.8f)
                arcTo(2f, 2f, 0f, false, false, 5f, 4.8f); lineTo(5f, 19.2f)
                arcTo(2f, 2f, 0f, false, false, 7f, 21.2f); lineTo(17f, 21.2f)
                arcTo(2f, 2f, 0f, false, false, 19f, 19.2f); lineTo(19f, 7.8f); close()
            }
            line { moveTo(14f, 2.8f); lineTo(14f, 7.8f); lineTo(19f, 7.8f) }
            line { moveTo(8.5f, 12.5f); lineTo(15.5f, 12.5f) }
            line { moveTo(8.5f, 16f); lineTo(13.5f, 16f) }
        }
    }

    /** Map pin (shared location): teardrop outline with a small circle, same line style. */
    val Location: ImageVector by lazy {
        icon("Location") {
            line {
                moveTo(12f, 21.2f)
                curveTo(8.6f, 17.6f, 5.5f, 13.9f, 5.5f, 10f)
                arcTo(6.5f, 6.5f, 0f, false, true, 18.5f, 10f)
                curveTo(18.5f, 13.9f, 15.4f, 17.6f, 12f, 21.2f)
                close()
            }
            line { circle(12f, 10f, 2.4f) }
        }
    }

    val Search: ImageVector by lazy {
        icon("Search") {
            line { circle(10.5f, 10.5f, 6.5f) }
            line { moveTo(15.3f, 15.3f); lineTo(20.5f, 20.5f) }
        }
    }

    val Lock: ImageVector by lazy {
        icon("Lock") {
            line { moveTo(8f, 10.5f); lineTo(8f, 7.5f); arcTo(4f, 4f, 0f, false, true, 16f, 7.5f); lineTo(16f, 10.5f) }
            line { roundRect(5f, 10.5f, 14f, 10.5f, 2.5f) }
            line { moveTo(12f, 14.5f); lineTo(12f, 17f) }
        }
    }

    private fun PathBuilder.bellShape() {
        moveTo(12f, 3.5f); arcTo(5.8f, 5.8f, 0f, false, true, 17.8f, 9.3f); lineTo(17.8f, 13.4f); lineTo(19.6f, 16.6f)
        lineTo(4.4f, 16.6f); lineTo(6.2f, 13.4f); lineTo(6.2f, 9.3f); arcTo(5.8f, 5.8f, 0f, false, true, 12f, 3.5f); close()
    }

    val Bell: ImageVector by lazy {
        icon("Bell") {
            line { bellShape() }
            line { moveTo(10f, 19.3f); arcTo(2.1f, 2.1f, 0f, false, false, 14f, 19.3f) }
        }
    }

    val Mute: ImageVector by lazy {
        icon("Mute") {
            line { bellShape() }
            line { moveTo(10f, 19.3f); arcTo(2.1f, 2.1f, 0f, false, false, 14f, 19.3f) }
            line { moveTo(4f, 3.5f); lineTo(20f, 20.5f) }
        }
    }

    val Timer: ImageVector by lazy {
        icon("Timer") {
            line { moveTo(10f, 2.8f); lineTo(14f, 2.8f) }
            line { circle(12f, 13.5f, 7.5f) }
            line { moveTo(12f, 13.5f); lineTo(12f, 9.5f) }
            line { moveTo(12f, 13.5f); lineTo(14.8f, 15.2f) }
        }
    }

    val ViewOnce: ImageVector by lazy {
        icon("ViewOnce") {
            line { circle(12f, 12f, 9f) }
            line { moveTo(10.4f, 9.2f); lineTo(12.6f, 7.8f); lineTo(12.6f, 16.4f) }
        }
    }

    val Poll: ImageVector by lazy {
        icon("Poll") {
            line(Mono, 2.2f) { moveTo(6f, 20f); lineTo(6f, 12f) }
            line(Mono, 2.2f) { moveTo(12f, 20f); lineTo(12f, 4.5f) }
            line(Mono, 2.2f) { moveTo(18f, 20f); lineTo(18f, 9f) }
        }
    }

    val Reply: ImageVector get() = BarIcons.Reply
    val Forward: ImageVector get() = BarIcons.Forward

    private fun PathBuilder.star() {
        moveTo(12f, 3.2f); lineTo(14.6f, 8.6f); lineTo(20.5f, 9.3f); lineTo(16.1f, 13.3f)
        lineTo(17.3f, 19.2f); lineTo(12f, 16.2f); lineTo(6.7f, 19.2f); lineTo(7.9f, 13.3f)
        lineTo(3.5f, 9.3f); lineTo(9.4f, 8.6f); close()
    }

    /** Filled star (starred message). */
    val Star: ImageVector by lazy { icon("Star") { fill(Mono) { star() }; line { star() } } }
    val StarOutline: ImageVector by lazy { icon("StarOutline") { line { star() } } }

    val Pin: ImageVector by lazy {
        icon("Pin") {
            line {
                moveTo(9f, 3.5f); lineTo(15f, 3.5f); lineTo(14f, 9f); lineTo(17.5f, 12.5f); lineTo(17.5f, 14.2f)
                lineTo(6.5f, 14.2f); lineTo(6.5f, 12.5f); lineTo(10f, 9f); close()
            }
            line { moveTo(12f, 14.2f); lineTo(12f, 20.8f) }
        }
    }

    val Edit: ImageVector get() = BarIcons.Edit
    val Delete: ImageVector get() = BarIcons.Delete

    /** A simple stylized "i": dot, stem with a small serif on top and a base. */
    val Info: ImageVector by lazy {
        icon("Info") {
            fill(Mono) { circle(12f, 5.2f, 1.5f) }
            line { moveTo(10f, 10f); lineTo(12f, 10f); lineTo(12f, 19.5f) }
            line { moveTo(9.5f, 19.5f); lineTo(14.5f, 19.5f) }
        }
    }

    private fun ImageVector.Builder.person(cx: Float) {
        line { circle(cx, 8f, 3.8f) }
        line { moveTo(cx - 7.5f, 20.5f); arcTo(7.5f, 6.8f, 0f, false, true, cx + 7.5f, 20.5f) }
    }

    val Person: ImageVector by lazy { icon("Person") { person(12f) } }

    val Group: ImageVector by lazy {
        icon("Group") {
            person(9.5f)
            line { moveTo(15.2f, 4.6f); arcTo(3.2f, 3.2f, 0f, false, true, 15.2f, 11.2f) }
            line { moveTo(18.2f, 14.2f); arcTo(6.5f, 6.2f, 0f, false, true, 22f, 20.5f) }
        }
    }

    private fun ImageVector.Builder.plus(cx: Float, cy: Float, r: Float) {
        line { moveTo(cx, cy - r); lineTo(cx, cy + r) }
        line { moveTo(cx - r, cy); lineTo(cx + r, cy) }
    }

    val PersonAdd: ImageVector by lazy { icon("PersonAdd") { person(9.5f); plus(19.5f, 8.5f, 2.7f) } }
    val GroupAdd: ImageVector by lazy {
        icon("GroupAdd") {
            person(8.5f)
            line { moveTo(14.2f, 4.6f); arcTo(3.2f, 3.2f, 0f, false, true, 14.2f, 11.2f) }
            line { moveTo(16.8f, 14.6f); arcTo(6.5f, 6.2f, 0f, false, true, 20.5f, 20.5f) }
            plus(20.2f, 5.5f, 2.3f)
        }
    }

    val Archive: ImageVector by lazy {
        icon("Archive") {
            line { roundRect(3f, 4.5f, 18f, 4.5f, 1.2f) }
            line {
                moveTo(4.5f, 9f); lineTo(4.5f, 18.5f); arcTo(2f, 2f, 0f, false, false, 6.5f, 20.5f)
                lineTo(17.5f, 20.5f); arcTo(2f, 2f, 0f, false, false, 19.5f, 18.5f); lineTo(19.5f, 9f)
            }
            line { moveTo(10f, 13f); lineTo(14f, 13f) }
        }
    }

    val Block: ImageVector by lazy {
        icon("Block") {
            line { circle(12f, 12f, 8.5f) }
            line { moveTo(6f, 6f); lineTo(18f, 18f) }
        }
    }

    val Check: ImageVector by lazy {
        icon("Check") {
            line { circle(12f, 12f, 9f) }
            line { moveTo(7.8f, 12.4f); lineTo(10.7f, 15.3f); lineTo(16.4f, 9.3f) }
        }
    }

    val Select: ImageVector by lazy {
        icon("Select") {
            line { roundRect(3.5f, 3.5f, 17f, 17f, 3.5f) }
            line { moveTo(7.8f, 12.3f); lineTo(10.7f, 15.2f); lineTo(16.4f, 9.2f) }
        }
    }

    /** Scopa stilizzata (svuota chat). */
    val Sparkles: ImageVector by lazy {
        icon("Sparkles") {
            line { moveTo(19.5f, 3.5f); lineTo(12.8f, 10.2f) }
            line {
                moveTo(10.6f, 9.4f); lineTo(14.6f, 13.4f); lineTo(12.5f, 20.5f)
                lineTo(3.5f, 11.5f); close()
            }
            line { moveTo(7f, 15f); lineTo(9.5f, 12.5f) }
        }
    }

    val Exit: ImageVector by lazy {
        icon("Exit") {
            line { moveTo(13.5f, 4f); lineTo(6.5f, 4f); arcTo(2f, 2f, 0f, false, false, 4.5f, 6f); lineTo(4.5f, 18f); arcTo(2f, 2f, 0f, false, false, 6.5f, 20f); lineTo(13.5f, 20f) }
            line { moveTo(10f, 12f); lineTo(20.5f, 12f) }
            line { moveTo(17f, 8.5f); lineTo(20.5f, 12f); lineTo(17f, 15.5f) }
        }
    }

    val Palette: ImageVector by lazy {
        icon("Palette") {
            line {
                moveTo(12f, 3f); arcTo(9f, 9f, 0f, false, false, 12f, 21f)
                arcToRelative(1.7f, 1.7f, 0f, false, false, 1.5f, -2.5f)
                arcToRelative(1.7f, 1.7f, 0f, false, true, 1.5f, -2.5f); lineTo(16.8f, 16f)
                arcTo(4.2f, 4.2f, 0f, false, false, 21f, 11.8f); arcTo(9f, 9f, 0f, false, false, 12f, 3f); close()
            }
            fill(Mono) { circle(7.8f, 11f, 1.2f) }
            fill(Mono) { circle(10.2f, 7.3f, 1.2f) }
            fill(Mono) { circle(14.6f, 7.3f, 1.2f) }
        }
    }

    val Settings: ImageVector by lazy {
        icon("Settings") {
            line { circle(12f, 12f, 3f) }
            line { circle(12f, 12f, 6.6f) }
            repeat(8) { i ->
                group(rotate = i * 45f, pivotX = 12f, pivotY = 12f) { line { moveTo(12f, 2.6f); lineTo(12f, 5.4f) } }
            }
        }
    }

    val Book: ImageVector by lazy {
        icon("Book") {
            line {
                moveTo(12f, 6f); quadTo(7.5f, 3.8f, 3f, 5f); lineTo(3f, 19f); quadTo(7.5f, 17.8f, 12f, 20f)
                quadTo(16.5f, 17.8f, 21f, 19f); lineTo(21f, 5f); quadTo(16.5f, 3.8f, 12f, 6f); close()
            }
            line { moveTo(12f, 6f); lineTo(12f, 20f) }
        }
    }

    /** White lightning bolt (Fast mode, on colored buttons). */
    val BoltWhite: ImageVector by lazy {
        icon("Bolt") { fill(White) { moveTo(13.5f, 2f); lineTo(4.5f, 13.5f); lineTo(11f, 13.5f); lineTo(9.8f, 22f); lineTo(19.5f, 9.8f); lineTo(12.8f, 9.8f); close() } }
    }

    /** White stylized onion (Tor, Invisible mode, on colored buttons). */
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
            line { roundRect(9f, 8f, 11.5f, 13f, 2f) }
            line {
                moveTo(15f, 8f); lineTo(15f, 5f); arcTo(2f, 2f, 0f, false, false, 13f, 3f); lineTo(5.5f, 3f)
                arcTo(2f, 2f, 0f, false, false, 3.5f, 5f); lineTo(3.5f, 14f); arcTo(2f, 2f, 0f, false, false, 5.5f, 16f); lineTo(9f, 16f)
            }
        }
    }

    val Download: ImageVector by lazy {
        icon("Download") {
            line { circle(12f, 12f, 9f) }
            line { moveTo(12f, 7f); lineTo(12f, 15f) }
            line { moveTo(8.7f, 11.8f); lineTo(12f, 15.1f); lineTo(15.3f, 11.8f) }
        }
    }

    /** Speech bubble with lines of text: voice note → text. */
    val Transcript: ImageVector by lazy {
        icon("Transcript") {
            line {
                moveTo(6f, 4f); lineTo(18f, 4f); arcTo(3f, 3f, 0f, false, true, 21f, 7f); lineTo(21f, 14f)
                arcTo(3f, 3f, 0f, false, true, 18f, 17f); lineTo(11.5f, 17f); lineTo(7f, 20.5f); lineTo(7f, 17f); lineTo(6f, 17f)
                arcTo(3f, 3f, 0f, false, true, 3f, 14f); lineTo(3f, 7f); arcTo(3f, 3f, 0f, false, true, 6f, 4f); close()
            }
            line { moveTo(7.5f, 9f); lineTo(16.5f, 9f) }
            line { moveTo(7.5f, 12.5f); lineTo(13.5f, 12.5f) }
        }
    }

    val Phone: ImageVector by lazy {
        icon("Phone") {
            line {
                moveTo(6.6f, 3.5f); lineTo(9.2f, 3.5f); lineTo(10.6f, 7.8f); lineTo(8.6f, 9.4f)
                quadTo(10.2f, 12.9f, 14.6f, 15.4f); lineTo(16.2f, 13.4f); lineTo(20.5f, 14.8f); lineTo(20.5f, 17.4f)
                arcTo(2.6f, 2.6f, 0f, false, true, 17.9f, 20f); quadTo(4f, 19f, 4f, 6.1f)
                arcTo(2.6f, 2.6f, 0f, false, true, 6.6f, 3.5f); close()
            }
        }
    }

    /** Smartphone (attachment "from the phone"). */
    val Smartphone: ImageVector by lazy {
        icon("Smartphone") {
            line { roundRect(6.5f, 2.5f, 11f, 19f, 2.6f) }
            line { moveTo(10.6f, 18.2f); lineTo(13.4f, 18.2f) }
        }
    }

    /**
     * Simplified Kumo symbol: the logo's K with the padlock in the middle (attachment "from Kumo",
     * i.e. from the encrypted storage).
     */
    val KumoMark: ImageVector by lazy {
        icon("KumoMark") {
            // Stem of the K.
            line { moveTo(5f, 3f); lineTo(5f, 21f) }
            // Padlock in the middle, where the arms meet (as in the logo), joined to the stem.
            line { moveTo(5f, 14f); lineTo(8f, 14f) }
            line(Mono, 1.5f) { moveTo(9.6f, 11.4f); lineTo(9.6f, 10.2f); arcTo(1.8f, 1.8f, 0f, false, true, 13.2f, 10.2f); lineTo(13.2f, 11.4f) }
            fill(Mono) { roundRect(8f, 11.4f, 6.8f, 5.2f, 1.2f) }
            // Arms of the K, from the padlock's corners.
            line { moveTo(14.4f, 11.2f); lineTo(19.5f, 3f) }
            line { moveTo(14.4f, 16.8f); lineTo(19.5f, 21f) }
        }
    }

    /** Crossed-out microphone (call: mic muted). */
    val MicOff: ImageVector by lazy {
        icon("MicOff") {
            line { roundRect(9f, 3f, 6f, 11f, 3f) }
            line { moveTo(5.5f, 11f); arcTo(6.5f, 6.5f, 0f, false, false, 18.5f, 11f) }
            line { moveTo(12f, 17.5f); lineTo(12f, 21f) }
            line { moveTo(4f, 3.5f); lineTo(20f, 20.5f) }
        }
    }

    /** Speaker with waves (call: speakerphone). */
    val Speaker: ImageVector by lazy {
        icon("Speaker") {
            line { moveTo(4f, 9.5f); lineTo(7.5f, 9.5f); lineTo(12f, 5.5f); lineTo(12f, 18.5f); lineTo(7.5f, 14.5f); lineTo(4f, 14.5f); close() }
            line { moveTo(15.5f, 9f); arcTo(4f, 4f, 0f, false, true, 15.5f, 15f) }
            line { moveTo(18f, 6.5f); arcTo(7.5f, 7.5f, 0f, false, true, 18f, 17.5f) }
        }
    }

    /** Plus (more reactions). */
    val Plus: ImageVector by lazy {
        icon("Plus") {
            line { moveTo(12f, 5f); lineTo(12f, 19f) }
            line { moveTo(5f, 12f); lineTo(19f, 12f) }
        }
    }

    /** Down arrow (minimize the call). */
    val ChevronDown: ImageVector by lazy {
        icon("ChevronDown") { line { moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f) } }
    }

    /** Shield with padlock: secure chat, Tor only (shown green with [SecureBadge]). */
    val Shield: ImageVector by lazy {
        icon("Shield") {
            line(Mono, 2f) {
                moveTo(12f, 2.5f); lineTo(20f, 5.5f); lineTo(20f, 11.5f)
                curveTo(20f, 16.5f, 16.5f, 20f, 12f, 21.5f)
                curveTo(7.5f, 20f, 4f, 16.5f, 4f, 11.5f); lineTo(4f, 5.5f); close()
            }
            line { moveTo(9.8f, 11f); lineTo(9.8f, 9.6f); arcTo(2.2f, 2.2f, 0f, false, true, 14.2f, 9.6f); lineTo(14.2f, 11f) }
            fill(Mono) { moveTo(9f, 11f); lineTo(15f, 11f); lineTo(15f, 15.6f); lineTo(9f, 15.6f); close() }
        }
    }

    /** Message ticks: queued (clock), sent, delivered, read (blue). */
    private val TickGray = SolidColor(Color(0xFF9AA7B4))
    private val TickBlue = Brush.linearGradient(listOf(Color(0xFF6BB8F0), Color(0xFF3A78C9)), Offset(0f, 0f), Offset(24f, 24f))

    val TickQueued: ImageVector by lazy {
        icon("TickQueued") {
            line(TickGray, 1.8f) { circle(12f, 12f, 7.5f) }
            line(TickGray, 1.8f) { moveTo(12f, 8f); lineTo(12f, 12.4f); lineTo(14.8f, 14f) }
        }
    }
    /** Scheduled message (calendar with clock hands): small grey in the bubble, normal in menus. */
    val TickScheduled: ImageVector by lazy { calendar("TickScheduled", TickGray, 1.8f) }
    val Scheduled: ImageVector by lazy { calendar("Scheduled", Mono, W) }

    private fun calendar(name: String, brush: Brush, width: Float) = icon(name) {
        fun stroke(path: PathBuilder.() -> Unit) = line(brush, width, path)
        stroke { moveTo(6f, 5.5f); lineTo(18f, 5.5f); arcTo(1.5f, 1.5f, 0f, false, true, 19.5f, 7f); lineTo(19.5f, 18.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 18f, 20f); lineTo(6f, 20f); arcTo(1.5f, 1.5f, 0f, false, true, 4.5f, 18.5f)
            lineTo(4.5f, 7f); arcTo(1.5f, 1.5f, 0f, false, true, 6f, 5.5f); close() }
        stroke { moveTo(4.5f, 9.5f); lineTo(19.5f, 9.5f) }
        stroke { moveTo(8.5f, 3.5f); lineTo(8.5f, 7f) }
        stroke { moveTo(15.5f, 3.5f); lineTo(15.5f, 7f) }
        stroke { moveTo(12f, 12f); lineTo(12f, 15f); lineTo(14.5f, 16.5f) }
    }

    val TickSent: ImageVector by lazy { icon("TickSent") { line(TickGray, 2.4f) { moveTo(5f, 12.6f); lineTo(9.6f, 17f); lineTo(19f, 7.4f) } } }
    val TickDelivered: ImageVector by lazy { doubleTick("TickDelivered", TickGray) }
    val TickRead: ImageVector by lazy { doubleTick("TickRead", TickBlue) }

    private fun doubleTick(name: String, brush: Brush) = icon(name) {
        line(brush, 2.3f) { moveTo(1.8f, 12.8f); lineTo(6.2f, 17f); lineTo(15.4f, 7.4f) }
        line(brush, 2.3f) { moveTo(10.6f, 16f); lineTo(11.6f, 17f); lineTo(20.8f, 7.4f) }
    }

    /** Main round button (send, new contact): teal-blue → midnight-blue gradient. */
    val ActionGradient: Brush = Brush.linearGradient(listOf(Color(0xFF2E7FA8), Color(0xFF1E3F73)))

    // ------------------------------------------------------------------ Costruzione

    private fun icon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply(block).build()

    private fun ImageVector.Builder.fill(brush: Brush, p: PathBuilder.() -> Unit) = path(fill = brush, pathBuilder = p)

    private fun ImageVector.Builder.line(brush: Brush = Mono, width: Float = W, p: PathBuilder.() -> Unit) = path(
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
     * Icon for a menu item starting with an emoji (e.g. "🔕 Mute"): the emoji is not shown, this
     * icon appears in its place. null = no icon.
     */
    fun forEmoji(emoji: String): ImageVector? = when (emoji.replace("️", "")) {
        "👤" -> Person
        "👥" -> Group
        "🗄", "📤" -> Archive
        "🚫", "⛔" -> Block
        "✅" -> Check
        "🧹" -> Sparkles
        "🗑" -> Delete
        "📷" -> Camera
        "🎥" -> Video
        "🖼" -> Gallery
        "📄" -> Document
        "📌" -> Pin
        "🔐", "🔒" -> Lock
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
        "↪" -> Forward
        "✏" -> Edit
        "📖" -> Book
        "📞" -> Phone
        "➕" -> PersonAdd
        "⬇" -> Download
        "📱" -> Document
        "📍" -> Location
        else -> null
    }
}

/** Preview (Android Studio only) of all icons. */
@androidx.compose.ui.tooling.preview.Preview(widthDp = 560, heightDp = 260, backgroundColor = 0xFF0B141A, showBackground = true)
@Composable
private fun KumoIconsPreview() {
    val all = with(KumoIcons) {
        listOf(
            Mic, Attach, Mute, Emoji, Keyboard, Camera, Gallery, Video, Document, Search, Lock, Bell, Timer, ViewOnce,
            Poll, Reply, Forward, Star, StarOutline, Pin, Edit, Delete, Info, Person, Group, PersonAdd, GroupAdd,
            Archive, Block, Check, Select, Sparkles, Exit, Palette, Settings, Book, Copy, Download, Phone, Smartphone, KumoMark,
            TickQueued, TickSent, TickDelivered, TickRead,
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
 * Menu item with a line icon. If [icon] is null and the text starts with an emoji, the emoji is
 * never shown in the text: it becomes the icon (if a matching one exists).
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

/** Button text without the leading emoji, with the matching line icon (if any). */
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

/** Shows a Kumo icon. */
@Composable
fun KumoIcon(icon: ImageVector, contentDescription: String?, size: Dp = 24.dp, modifier: Modifier = Modifier) {
    Image(rememberVectorPainter(icon), contentDescription = contentDescription, modifier = modifier.size(size))
}

/**
 * Splits off an item's leading emoji (e.g. "🔕 Mute notifications"): returns the matching
 * icon (or null) and the text WITHOUT the emoji (even if the emoji is unknown).
 */
fun splitMenuLabel(label: String): Pair<ImageVector?, String> {
    val space = label.indexOf(' ')
    if (space <= 0 || space > 4) return null to label
    val head = label.substring(0, space)
    // "ℹ" (info) is a letter for Android: it must still be treated as an emoji.
    if (head.any { it.isLetterOrDigit() && it != 'ℹ' }) return null to label
    return KumoIcons.forEmoji(head) to label.substring(space).trimStart()
}
