package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.compose.ui.use
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The emoji of the panel are drawn in color by the system font (not as empty boxes or gray). */
class EmojiRenderTest {
    @Test fun emojiAreDrawnInColor() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val image = ImageComposeScene(200, 80).use { scene ->
            scene.setContent {
                Box(Modifier.fillMaxSize().background(Color.Black)) { Text("😀❤️👍", fontSize = 40.sp) }
            }
            scene.render()
        }
        val pixels = org.jetbrains.skia.Bitmap.makeFromImage(image)
        var colored = 0
        for (x in 0 until pixels.width) for (y in 0 until pixels.height) {
            val c = pixels.getColor(x, y)
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            if (maxOf(r, g, b) - minOf(r, g, b) > 80) colored++
        }
        assertTrue("color pixels: $colored", colored > 500)
    }

    @Test fun everyPanelEmojiIsShort() {
        // Each one fits a reaction (the phone's limit) and none is empty.
        Emoji.categories.flatMap { it.items }.forEach { e ->
            assertTrue(e, e.isNotBlank() && app.kumo.desktop.peer.PeerWire.ownReaction(e) == e)
        }
    }
}
