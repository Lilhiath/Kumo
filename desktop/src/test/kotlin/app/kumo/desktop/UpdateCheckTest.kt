package app.kumo.desktop

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {

    private fun release(tag: String, vararg assets: String, draft: Boolean = false, pre: Boolean = false) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$pre,"html_url":"https://github.com/Lilhiath/Kumo/releases/tag/$tag",""" +
            """"assets":[${assets.joinToString(",") { """{"name":"$it"}""" }}]}"""

    @Test
    fun `versions compare by number`() {
        assertTrue(UpdateCheck.compare("0.1.10", "0.1.9") > 0)
        assertTrue(UpdateCheck.compare("0.2", "0.1.9") > 0)
        assertEquals(0, UpdateCheck.compare("1.0", "1.0.0"))
        assertTrue(UpdateCheck.compare("0.1.2", "0.1.3") < 0)
    }

    @Test
    fun `the newest desktop file wins, drafts, prereleases and phone-only releases are ignored`() {
        val json = "[" + listOf(
            release("v1.22.0", "Kumo-1.22.0-arm64-v8a.apk"),
            release("v1.21.5", "Kumo-desktop-0.9.0-windows-x64.msi", pre = true),
            release("v1.21.4", "Kumo-desktop-0.8.0-windows-x64.msi", draft = true),
            release("v1.21.0", "Kumo-desktop-0.2.0-windows-x64.msi", "Kumo-desktop-0.2.0-linux-x64.deb", "SHA256SUMS-desktop.txt"),
            release("v1.20.1", "Kumo-desktop-0.1.2-windows-x64.msi"),
        ).joinToString(",") + "]"
        val u = UpdateCheck.newer(json, "0.1.2")!!
        assertEquals("0.2.0", u.version)
        assertEquals("https://github.com/Lilhiath/Kumo/releases/tag/v1.21.0", u.page)
        assertNull("nothing newer", UpdateCheck.newer(json, "0.2.0"))
        assertNull("not JSON", UpdateCheck.newer("<html>", "0.1.0"))
    }

    @Test
    fun `a release page elsewhere is never offered`() {
        val json = """[{"draft":false,"prerelease":false,"html_url":"https://evil.example/x","assets":[{"name":"Kumo-desktop-9.0.0-windows-x64.msi"}]}]"""
        assertEquals(UpdateCheck.RELEASES_PAGE, UpdateCheck.newer(json, "0.1.0")!!.page)
    }

    @Test
    fun `choices survive a restart`() {
        val dir = Files.createTempDirectory("kumo-upd").toFile()
        try {
            assertTrue(UpdatePrefs(dir).enabled)
            UpdatePrefs(dir).apply { skip("0.2.0"); enabled = false }
            val p = UpdatePrefs(dir)
            assertFalse(p.enabled)
            assertEquals("0.2.0", p.skipped)
            p.enabled = true
            assertTrue(UpdatePrefs(dir).enabled)
        } finally {
            dir.deleteRecursively()
        }
    }
}
