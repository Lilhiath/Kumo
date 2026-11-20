package com.example.tuio.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Icone lineari monocromatiche per la barra della selezione (stile delle app di messaggistica):
 * tratto arrotondato, nessuna sfumatura. Si mostrano con `Icon(...)`, che le colora con il tint.
 */
object BarIcons {
    private const val STROKE = 2.1f

    private fun icon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply(block).build()

    private fun ImageVector.Builder.line(d: PathBuilder.() -> Unit) = path(
        fill = null,
        stroke = SolidColor(Color.White),
        strokeLineWidth = STROKE,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
        pathBuilder = d,
    )

    private fun ImageVector.Builder.solid(d: PathBuilder.() -> Unit) =
        path(fill = SolidColor(Color.White), pathBuilder = d)

    private fun PathBuilder.star() {
        moveTo(12f, 3.2f); lineTo(14.6f, 8.6f); lineTo(20.5f, 9.3f); lineTo(16.1f, 13.3f)
        lineTo(17.3f, 19.2f); lineTo(12f, 16.2f); lineTo(6.7f, 19.2f); lineTo(7.9f, 13.3f)
        lineTo(3.5f, 9.3f); lineTo(9.4f, 8.6f); close()
    }

    private fun PathBuilder.dot(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcTo(r, r, 0f, true, true, cx + r, cy)
        arcTo(r, r, 0f, true, true, cx - r, cy)
        close()
    }

    val Back: ImageVector by lazy {
        icon("BarBack") {
            line { moveTo(20f, 12f); lineTo(4.5f, 12f) }
            line { moveTo(11f, 5f); lineTo(4f, 12f); lineTo(11f, 19f) }
        }
    }

    val Reply: ImageVector by lazy {
        icon("BarReply") {
            line { moveTo(9.5f, 5.5f); lineTo(4f, 11f); lineTo(9.5f, 16.5f) }
            line { moveTo(4.6f, 11f); lineTo(13.5f, 11f); arcTo(6.5f, 6.5f, 0f, false, true, 20f, 17.5f); lineTo(20f, 19f) }
        }
    }

    val Star: ImageVector by lazy { icon("BarStar") { line { star() } } }

    val StarFilled: ImageVector by lazy {
        icon("BarStarFilled") {
            solid { star() }
            line { star() }
        }
    }

    val Delete: ImageVector by lazy {
        icon("BarDelete") {
            line { moveTo(4f, 6.5f); lineTo(20f, 6.5f) }
            line { moveTo(9f, 6.5f); lineTo(9f, 4f); lineTo(15f, 4f); lineTo(15f, 6.5f) }
            line {
                moveTo(6f, 6.5f); lineTo(6.9f, 18.8f)
                arcTo(1.5f, 1.5f, 0f, false, false, 8.4f, 20.2f); lineTo(15.6f, 20.2f)
                arcTo(1.5f, 1.5f, 0f, false, false, 17.1f, 18.8f); lineTo(18f, 6.5f)
            }
            line { moveTo(10.2f, 10f); lineTo(10.2f, 16.5f) }
            line { moveTo(13.8f, 10f); lineTo(13.8f, 16.5f) }
        }
    }

    /** Inoltra: freccia curva con doppia punta. */
    val Forward: ImageVector by lazy {
        icon("BarForward") {
            line { moveTo(2.8f, 18.5f); lineTo(2.8f, 17f); arcTo(5.5f, 5.5f, 0f, false, true, 8.3f, 11.5f); lineTo(15.2f, 11.5f) }
            line { moveTo(11.5f, 7f); lineTo(16f, 11.5f); lineTo(11.5f, 16f) }
            line { moveTo(16f, 7f); lineTo(20.5f, 11.5f); lineTo(16f, 16f) }
        }
    }

    val Edit: ImageVector by lazy {
        icon("BarEdit") {
            line {
                moveTo(4f, 20f); lineTo(4.8f, 16.2f); lineTo(15.5f, 5.5f)
                arcTo(1.9f, 1.9f, 0f, false, true, 18.5f, 8.5f); lineTo(7.8f, 19.2f); close()
            }
            line { moveTo(13.5f, 7.5f); lineTo(16.5f, 10.5f) }
        }
    }

    /** ⋮ ben visibile: tre punti pieni e grandi. */
    val More: ImageVector by lazy {
        icon("BarMore") {
            solid { dot(12f, 5f, 2.2f) }
            solid { dot(12f, 12f, 2.2f) }
            solid { dot(12f, 19f, 2.2f) }
        }
    }
}
