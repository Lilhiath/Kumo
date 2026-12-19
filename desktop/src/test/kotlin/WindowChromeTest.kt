import androidx.compose.ui.graphics.Color
import app.kumo.desktop.Bar
import app.kumo.desktop.WindowChrome
import kotlin.test.Test
import kotlin.test.assertEquals

class WindowChromeTest {
    @Test
    fun `colors go to Windows as COLORREF 0x00BBGGRR`() {
        assertEquals(0x00342C1F, WindowChrome.colorRef(Bar)) // #1F2C34
        assertEquals(0x000000FF, WindowChrome.colorRef(Color(0xFFFF0000)))
        assertEquals(0x00FF0000, WindowChrome.colorRef(Color(0x800000FF))) // alpha ignored
    }
}
