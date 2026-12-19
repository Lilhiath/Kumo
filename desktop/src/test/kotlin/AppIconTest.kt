import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The phone's icon reaches the window/tray (classpath) and the Windows packages (kumo.ico). */
class AppIconTest {
    @Test
    fun `window icon is on the classpath and decodes`() {
        // ImageIO, not Skia: Skia needs libGL, missing on headless build machines (Docker).
        val bytes = assertNotNull(javaClass.classLoader.getResourceAsStream("icons/kumo.png")).use { it.readBytes() }
        val image = assertNotNull(javax.imageio.ImageIO.read(bytes.inputStream()))
        assertEquals(512, image.width)
        assertEquals(512, image.height)
    }

    @Test
    fun `ico has the sizes Windows asks for`() {
        val ico = ByteBuffer.wrap(File("icons/kumo.ico").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, ico.getShort(0).toInt())
        assertEquals(1, ico.getShort(2).toInt()) // icon, not cursor
        val count = ico.getShort(4).toInt()
        val sizes = (0 until count).map { i -> (ico.get(6 + 16 * i).toInt() and 0xFF).let { if (it == 0) 256 else it } }
        assertTrue(sizes.containsAll(listOf(16, 24, 32, 48, 256)), "sizes: $sizes")
        for (i in 0 until count) {
            val length = ico.getInt(6 + 16 * i + 8)
            val offset = ico.getInt(6 + 16 * i + 12)
            assertTrue(offset + length <= ico.capacity())
            // PNG frame signature
            assertEquals(0x89.toByte(), ico.get(offset)); assertEquals('P'.code.toByte(), ico.get(offset + 1))
        }
    }
}
