package com.example.tuio.ui.settings

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Settings icons: thin stroke, single color (colored with Icon/tint), understated line icons.
 * Drawn for Kumo.
 */
object SettingsIcons {
    private fun icon(name: String, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = block,
            )
        }.build()

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcToRelative(r, r, 0f, true, true, 2 * r, 0f)
        arcToRelative(r, r, 0f, true, true, -2 * r, 0f)
        close()
    }

    private fun PathBuilder.roundRect(x: Float, y: Float, w: Float, h: Float, r: Float) {
        moveTo(x + r, y); lineTo(x + w - r, y); arcTo(r, r, 0f, false, true, x + w, y + r)
        lineTo(x + w, y + h - r); arcTo(r, r, 0f, false, true, x + w - r, y + h)
        lineTo(x + r, y + h); arcTo(r, r, 0f, false, true, x, y + h - r)
        lineTo(x, y + r); arcTo(r, r, 0f, false, true, x + r, y); close()
    }

    /** Shield with keyhole: privacy and security. */
    val Shield: ImageVector by lazy {
        icon("Shield") {
            moveTo(12f, 2.8f); lineTo(19.5f, 5.6f); lineTo(19.5f, 11.5f)
            curveTo(19.5f, 16f, 16.3f, 19.4f, 12f, 21.2f); curveTo(7.7f, 19.4f, 4.5f, 16f, 4.5f, 11.5f); lineTo(4.5f, 5.6f); close()
            roundRect(9f, 10.6f, 6f, 5f, 1.2f)
            moveTo(10.2f, 10.6f); lineTo(10.2f, 9.3f); arcTo(1.8f, 1.8f, 0f, false, true, 13.8f, 9.3f); lineTo(13.8f, 10.6f)
        }
    }

    /** Laptop: linked computers. */
    val Laptop: ImageVector by lazy {
        icon("Laptop") {
            roundRect(5f, 5f, 14f, 10f, 1.5f)
            moveTo(2.5f, 18.5f); lineTo(21.5f, 18.5f)
            moveTo(10f, 16.8f); lineTo(14f, 16.8f)
        }
    }

    /** Due fumetti: chat. */
    val Chats: ImageVector by lazy {
        icon("Chats") {
            moveTo(4f, 5.5f); arcTo(1.5f, 1.5f, 0f, false, true, 5.5f, 4f); lineTo(14.5f, 4f); arcTo(1.5f, 1.5f, 0f, false, true, 16f, 5.5f)
            lineTo(16f, 11.5f); arcTo(1.5f, 1.5f, 0f, false, true, 14.5f, 13f); lineTo(8f, 13f); lineTo(5f, 15.5f); lineTo(5f, 13f)
            arcTo(1.5f, 1.5f, 0f, false, true, 4f, 11.5f); close()
            moveTo(18f, 8f); lineTo(18.5f, 8f); arcTo(1.5f, 1.5f, 0f, false, true, 20f, 9.5f); lineTo(20f, 15.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 19f, 17f); lineTo(19f, 19.5f); lineTo(16f, 17f); lineTo(10.5f, 17f)
            arcTo(1.5f, 1.5f, 0f, false, true, 9f, 15.5f); lineTo(9f, 15f)
        }
    }

    /** Disk with a sector: storage and data. */
    val Storage: ImageVector by lazy {
        icon("Storage") {
            circle(12f, 12f, 8.5f)
            moveTo(12f, 3.5f); lineTo(12f, 12f); lineTo(19.4f, 16.2f)
        }
    }

    /** Three people: groups. */
    val Groups: ImageVector by lazy {
        icon("Groups") {
            circle(12f, 8f, 2.8f)
            moveTo(6.8f, 18.5f); arcTo(5.2f, 5f, 0f, false, true, 17.2f, 18.5f)
            circle(5.6f, 10f, 1.9f)
            moveTo(2.5f, 17f); arcTo(3.3f, 3.2f, 0f, false, true, 6.6f, 14.1f)
            circle(18.4f, 10f, 1.9f)
            moveTo(21.5f, 17f); arcTo(3.3f, 3.2f, 0f, false, true, 17.4f, 14.1f)
        }
    }

    /** Bell with lightning: notifications and battery. */
    val Battery: ImageVector by lazy {
        icon("Battery") {
            roundRect(7f, 4.5f, 10f, 16.5f, 2f)
            moveTo(10f, 2.8f); lineTo(14f, 2.8f)
            moveTo(12.8f, 8f); lineTo(10.2f, 12.6f); lineTo(13.4f, 12.6f); lineTo(11.2f, 17.4f)
        }
    }

    /** Bell: text in notifications. */
    val Bell: ImageVector by lazy {
        icon("Bell") {
            moveTo(6f, 16.5f); lineTo(6f, 11f); arcTo(6f, 6f, 0f, false, true, 18f, 11f); lineTo(18f, 16.5f)
            lineTo(19.5f, 18f); lineTo(4.5f, 18f); close()
            moveTo(10f, 20.5f); arcTo(2.2f, 2.2f, 0f, false, false, 14f, 20.5f)
            moveTo(12f, 3.2f); lineTo(12f, 5f)
        }
    }

    /** Box with arrow: encrypted backup. */
    val Backup: ImageVector by lazy {
        icon("Backup") {
            moveTo(6.5f, 18.5f); arcTo(4.5f, 4.5f, 0f, false, true, 6.8f, 9.6f); arcTo(5.6f, 5.6f, 0f, false, true, 17.6f, 9.4f)
            arcTo(4.6f, 4.6f, 0f, false, true, 17.5f, 18.5f)
            moveTo(12f, 19.5f); lineTo(12f, 12.2f)
            moveTo(9.4f, 14.6f); lineTo(12f, 12f); lineTo(14.6f, 14.6f)
        }
    }

    /** Globo: lingua. */
    val Language: ImageVector by lazy {
        icon("Language") {
            circle(12f, 12f, 8.5f)
            moveTo(3.5f, 12f); lineTo(20.5f, 12f)
            moveTo(12f, 3.5f); curveTo(9.2f, 6.5f, 9.2f, 17.5f, 12f, 20.5f)
            moveTo(12f, 3.5f); curveTo(14.8f, 6.5f, 14.8f, 17.5f, 12f, 20.5f)
        }
    }

    /** Libro aperto: guida. */
    val Guide: ImageVector by lazy {
        icon("Guide") {
            moveTo(12f, 6.5f); curveTo(9.5f, 4.8f, 6f, 4.6f, 3f, 5.4f); lineTo(3f, 18.6f); curveTo(6f, 17.8f, 9.5f, 18f, 12f, 19.7f)
            curveTo(14.5f, 18f, 18f, 17.8f, 21f, 18.6f); lineTo(21f, 5.4f); curveTo(18f, 4.6f, 14.5f, 4.8f, 12f, 6.5f); close()
            moveTo(12f, 6.5f); lineTo(12f, 19.7f)
        }
    }

    /** Lucchetto: blocco app. */
    val Lock: ImageVector by lazy {
        icon("Lock") {
            roundRect(5.5f, 10.5f, 13f, 10f, 2f)
            moveTo(8.5f, 10.5f); lineTo(8.5f, 7.5f); arcTo(3.5f, 3.5f, 0f, false, true, 15.5f, 7.5f); lineTo(15.5f, 10.5f)
            moveTo(12f, 14.6f); lineTo(12f, 16.6f)
        }
    }

    /** Double tick: read receipts. */
    val Ticks: ImageVector by lazy {
        icon("Ticks") {
            moveTo(2.5f, 12.5f); lineTo(6.5f, 16.5f); lineTo(14.5f, 7.5f)
            moveTo(11f, 15.2f); lineTo(12.3f, 16.5f); lineTo(21.5f, 7.5f)
        }
    }

    /** Chain links: links. */
    val Link: ImageVector by lazy {
        icon("Link") {
            moveTo(10.5f, 13.5f); curveTo(11.8f, 14.8f, 13.7f, 14.8f, 15f, 13.5f); lineTo(18.2f, 10.3f)
            curveTo(19.5f, 9f, 19.5f, 7.1f, 18.2f, 5.8f); curveTo(16.9f, 4.5f, 15f, 4.5f, 13.7f, 5.8f); lineTo(12.4f, 7.1f)
            moveTo(13.5f, 10.5f); curveTo(12.2f, 9.2f, 10.3f, 9.2f, 9f, 10.5f); lineTo(5.8f, 13.7f)
            curveTo(4.5f, 15f, 4.5f, 16.9f, 5.8f, 18.2f); curveTo(7.1f, 19.5f, 9f, 19.5f, 10.3f, 18.2f); lineTo(11.6f, 16.9f)
        }
    }

    /** Box with outward arrow: open with another app. */
    val External: ImageVector by lazy {
        icon("External") {
            moveTo(18.5f, 13.5f); lineTo(18.5f, 18f); arcTo(1.5f, 1.5f, 0f, false, true, 17f, 19.5f); lineTo(6f, 19.5f)
            arcTo(1.5f, 1.5f, 0f, false, true, 4.5f, 18f); lineTo(4.5f, 7f); arcTo(1.5f, 1.5f, 0f, false, true, 6f, 5.5f); lineTo(10.5f, 5.5f)
            moveTo(14f, 4.5f); lineTo(19.5f, 4.5f); lineTo(19.5f, 10f)
            moveTo(19.5f, 4.5f); lineTo(11f, 13f)
        }
    }

    /** Cerchio barrato: utenti bloccati. */
    val Block: ImageVector by lazy {
        icon("Block") {
            circle(12f, 12f, 8.5f)
            moveTo(6f, 6f); lineTo(18f, 18f)
        }
    }

    /** Biglietto: inviti. */
    val Ticket: ImageVector by lazy {
        icon("Ticket") {
            moveTo(3.5f, 7f); lineTo(20.5f, 7f); lineTo(20.5f, 10f); arcTo(2f, 2f, 0f, false, false, 20.5f, 14f); lineTo(20.5f, 17f)
            lineTo(3.5f, 17f); lineTo(3.5f, 14f); arcTo(2f, 2f, 0f, false, false, 3.5f, 10f); close()
            moveTo(14.5f, 7.5f); lineTo(14.5f, 9f); moveTo(14.5f, 11.3f); lineTo(14.5f, 12.7f); moveTo(14.5f, 15f); lineTo(14.5f, 16.5f)
        }
    }

    /** Picture with mountains: wallpapers and images. */
    val Image: ImageVector by lazy {
        icon("Image") {
            roundRect(3.5f, 4.5f, 17f, 15f, 2f)
            circle(8.5f, 9.5f, 1.6f)
            moveTo(3.8f, 17.5f); lineTo(9.5f, 12.5f); lineTo(13f, 15.5f); lineTo(15.5f, 13.2f); lineTo(20.2f, 17.5f)
        }
    }

    /** Phone with lines: chat list. */
    val Phone: ImageVector by lazy {
        icon("Phone") {
            roundRect(6.5f, 2.8f, 11f, 18.4f, 2.2f)
            moveTo(9f, 7.5f); lineTo(15f, 7.5f)
            moveTo(9f, 10.5f); lineTo(15f, 10.5f)
            moveTo(9f, 13.5f); lineTo(13f, 13.5f)
            moveTo(11f, 18.2f); lineTo(13f, 18.2f)
        }
    }

    /** Scatola d'archivio: chat archiviate. */
    val Archive: ImageVector by lazy {
        icon("Archive") {
            roundRect(3.5f, 4.5f, 17f, 4f, 1f)
            moveTo(5f, 8.5f); lineTo(5f, 18f); arcTo(1.5f, 1.5f, 0f, false, false, 6.5f, 19.5f); lineTo(17.5f, 19.5f)
            arcTo(1.5f, 1.5f, 0f, false, false, 19f, 18f); lineTo(19f, 8.5f)
            moveTo(10f, 12f); lineTo(14f, 12f)
        }
    }

    /** Videocamera: video. */
    val Video: ImageVector by lazy {
        icon("Video") {
            roundRect(3f, 6.5f, 12.5f, 11f, 2f)
            moveTo(15.5f, 10.5f); lineTo(21f, 7.5f); lineTo(21f, 16.5f); lineTo(15.5f, 13.5f)
        }
    }

    /** Circular arrow: restore. */
    val Restore: ImageVector by lazy {
        icon("Restore") {
            moveTo(4.5f, 12f); arcTo(7.5f, 7.5f, 0f, true, true, 6.7f, 17.3f)
            moveTo(2.5f, 10f); lineTo(4.5f, 12.2f); lineTo(6.7f, 10.2f)
            moveTo(12f, 8f); lineTo(12f, 12f); lineTo(14.8f, 13.8f)
        }
    }

    /** Persona: nome. */
    val Person: ImageVector by lazy {
        icon("Person") {
            circle(12f, 8f, 3.8f)
            moveTo(4.5f, 20f); arcTo(7.5f, 6.5f, 0f, false, true, 19.5f, 20f)
        }
    }

    /** Sheet with lines: legal notes. */
    val Legal: ImageVector by lazy {
        icon("Legal") {
            moveTo(6f, 3f); lineTo(14.5f, 3f); lineTo(18.5f, 7f); lineTo(18.5f, 21f); lineTo(6f, 21f); close()
            moveTo(14.5f, 3f); lineTo(14.5f, 7f); lineTo(18.5f, 7f)
            moveTo(9f, 11f); lineTo(15.5f, 11f)
            moveTo(9f, 14f); lineTo(15.5f, 14f)
            moveTo(9f, 17f); lineTo(13f, 17f)
        }
    }

    /** Key: identity and codes. */
    val Key: ImageVector by lazy {
        icon("Key") {
            circle(7.5f, 12f, 3.6f)
            moveTo(11.1f, 12f); lineTo(20.5f, 12f); lineTo(20.5f, 15f)
            moveTo(17f, 12f); lineTo(17f, 14.6f)
        }
    }

    /** Bridge: Tor bridges (connect where Tor is blocked). */
    val Bridge: ImageVector by lazy {
        icon("Bridge") {
            moveTo(2.5f, 15f); lineTo(21.5f, 15f)
            moveTo(3.5f, 15f); curveTo(6f, 9f, 18f, 9f, 20.5f, 15f)
            moveTo(7f, 11.6f); lineTo(7f, 19f)
            moveTo(12f, 10.5f); lineTo(12f, 19f)
            moveTo(17f, 11.6f); lineTo(17f, 19f)
        }
    }

    /** Stopwatch: timed messages. */
    val Timer: ImageVector by lazy {
        icon("Timer") {
            circle(12f, 13.5f, 7.5f)
            moveTo(12f, 13.5f); lineTo(12f, 9.5f)
            moveTo(12f, 13.5f); lineTo(14.8f, 15.2f)
            moveTo(10f, 3f); lineTo(14f, 3f)
            moveTo(18.2f, 6.6f); lineTo(19.6f, 5.2f)
        }
    }

    /** Speech bubble with exclamation mark: report a problem. */
    val Report: ImageVector by lazy {
        icon("Report") {
            roundRect(3.5f, 4f, 17f, 12.5f, 2.2f)
            moveTo(8f, 16.5f); lineTo(7f, 20.5f); lineTo(12f, 16.5f)
            moveTo(12f, 7.3f); lineTo(12f, 11.3f)
            moveTo(12f, 13.6f); lineTo(12f, 13.7f)
        }
    }
}
