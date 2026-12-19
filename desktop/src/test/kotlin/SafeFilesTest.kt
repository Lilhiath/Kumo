import app.kumo.desktop.SafeFiles
import app.kumo.desktop.peer.PeerWire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Names of files from contacts can't hide what they are, and programs get a warning. */
class SafeFilesTest {
    @Test
    fun `bidi and invisible characters can't disguise an extension`() {
        // "fattura‮fdp.exe" is displayed as "fatturaexe.pdf"
        assertEquals("fatturafdp.exe", SafeFiles.name("fattura‮fdp.exe"))
        assertEquals("ab.exe", SafeFiles.name("a​b.exe"))
        assertTrue(SafeFiles.isRisky(SafeFiles.name("fattura‮fdp.exe")))
    }

    @Test
    fun `trailing dots and spaces dropped by Windows don't skip the warning`() {
        assertEquals("a.exe", SafeFiles.name("a.exe."))
        assertEquals("a.exe", SafeFiles.name("a.exe . . "))
        assertTrue(SafeFiles.isRisky("a.exe."))
        assertTrue(SafeFiles.isRisky("a.EXE "))
    }

    @Test
    fun `no paths, no hidden files, no device names`() {
        assertEquals("_.._Windows_x.dll", SafeFiles.name("/../Windows/x.dll"))
        assertEquals("bashrc", SafeFiles.name(".bashrc"))
        assertEquals("_CON.txt", SafeFiles.name("CON.txt"))
        assertEquals("_nul", SafeFiles.name("nul"))
        assertEquals("_COM1.log", SafeFiles.name("COM1.log"))
        assertEquals("console.txt", SafeFiles.name("console.txt"))
        assertEquals("file", SafeFiles.name(" . . "))
        assertEquals("Kumo_1", SafeFiles.name("‮", fallback = "Kumo_1"))
    }

    @Test
    fun `long names keep their extension`() {
        val n = SafeFiles.name("x".repeat(400) + ".exe")
        assertTrue(n.length <= 150 && n.endsWith(".exe"))
        assertTrue(SafeFiles.isRisky(n))
    }

    @Test
    fun `programs, scripts, shortcuts and macro documents are risky, documents and media are not`() {
        listOf("setup.msi", "x.ps1", "a.lnk", "b.url", "c.hta", "d.docm", "e.xlam", "f.iso", "g.desktop", "h.AppImage", "i.scr", "j.vhdx", "k.msix", "l.settingcontent-ms")
            .forEach { assertTrue(SafeFiles.isRisky(it), it) }
        listOf("foto.jpg", "doc.pdf", "nota.txt", "video.mp4", "tabella.xlsx", "archivio.zip", "senza_estensione")
            .forEach { assertFalse(SafeFiles.isRisky(it), it) }
    }

    @Test
    fun `the peer protocol uses the same rules`() {
        assertEquals("a.exe", PeerWire.fileName("a.exe."))
        assertEquals("_PRN", PeerWire.fileName("PRN"))
    }
}
