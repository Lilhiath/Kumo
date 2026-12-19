package app.kumo.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.ptr.IntByReference
import java.awt.Window

/**
 * Paints the Windows title bar in the app's colors, so that it looks like part of Kumo and not
 * a white strip above it. It stays the system's own title bar (dragging, snap layouts, double
 * click, keyboard and screen readers keep working): only DWM's colors change.
 *
 * Windows 11: caption, text and border in the app's colors. Windows 10: the dark title bar only
 * (it has no custom colors). Other systems, or any failure: the window is left as it is.
 */
object WindowChrome {
    // DWMWINDOWATTRIBUTE values (dwmapi.h).
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE_OLD = 19 // Windows 10 1809-1909
    private const val DWMWA_BORDER_COLOR = 34
    private const val DWMWA_CAPTION_COLOR = 35
    private const val DWMWA_TEXT_COLOR = 36

    private interface Dwmapi : Library {
        fun DwmSetWindowAttribute(hwnd: HWND, attribute: Int, value: Pointer, size: Int): Int
    }

    private val dwm: Dwmapi? by lazy {
        if (!System.getProperty("os.name").startsWith("Windows")) null
        else runCatching { Native.load("dwmapi", Dwmapi::class.java) }.getOrNull()
    }

    /** Colors the window's title bar now, or as soon as it has a native handle. */
    fun apply(window: Window, caption: Color = Bar, text: Color = TextPrimary) {
        val api = dwm ?: return
        if (!window.isDisplayable) {
            window.addWindowListener(object : java.awt.event.WindowAdapter() {
                override fun windowOpened(e: java.awt.event.WindowEvent) {
                    window.removeWindowListener(this)
                    apply(window, caption, text)
                }
            })
            return
        }
        runCatching {
            val hwnd = HWND(Native.getComponentPointer(window) ?: return)
            if (set(api, hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, 1) != S_OK) set(api, hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE_OLD, 1)
            // Not supported before Windows 11 build 22000: the call fails and nothing changes.
            set(api, hwnd, DWMWA_CAPTION_COLOR, colorRef(caption))
            set(api, hwnd, DWMWA_TEXT_COLOR, colorRef(text))
            set(api, hwnd, DWMWA_BORDER_COLOR, colorRef(caption))
        }
    }

    private const val S_OK = 0

    private fun set(api: Dwmapi, hwnd: HWND, attribute: Int, value: Int): Int {
        val v = IntByReference(value)
        return api.DwmSetWindowAttribute(hwnd, attribute, v.pointer, 4)
    }

    /** Win32 COLORREF: 0x00BBGGRR, alpha ignored. */
    internal fun colorRef(color: Color): Int {
        val argb = color.toArgb()
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (b shl 16) or (g shl 8) or r
    }
}
