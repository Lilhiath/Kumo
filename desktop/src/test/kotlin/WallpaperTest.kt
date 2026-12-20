import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.account.AttachmentStore
import app.kumo.desktop.account.MessageDb
import app.kumo.desktop.account.Wallpapers
import app.kumo.desktop.account.Wallpapers.Choice
import app.kumo.desktop.account.Wallpapers.Preset
import app.kumo.desktop.account.Wallpapers.Slot
import app.kumo.desktop.peer.Hello
import app.kumo.desktop.peer.PeerStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File

/** Wallpapers of the desktop account: slots, fallback, encrypted images and their cleanup. */
class WallpaperTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    private lateinit var dir: File

    private fun store(): PeerStore {
        dir = TestDirs.create("kumo-wall")
        return PeerStore(MessageDb.open(dir, SecretVault(dir, MemoryGuard())), AttachmentStore(dir))
    }

    private fun PeerStore.newContact(name: String): Long {
        val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        return authorizePeer(key, Hello(name, ByteArray(32) { 7 }, createInviteToken(), postQuantum = true))!!
    }

    private fun picture(w: Int = 3000, h: Int = 1500) = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also {
        val g = it.createGraphics(); g.color = java.awt.Color(200, 40, 90); g.fillRect(0, 0, w, h); g.dispose()
    }

    /** Every file the attachment store keeps, as bytes (to look for plaintext). */
    private fun storedFiles() = dir.walkTopDown().filter { it.isFile && it.length() > 1000 }.toList()

    @Test
    fun `a chat uses its own wallpaper, else the one of all chats`() {
        val s = store()
        val a = s.newContact("Anna"); val b = s.newContact("Bruno")
        assertEquals("", Wallpapers.forChat(s, a))
        Wallpapers.apply(s, Slot.AllChats, Choice.Of(Preset.SUNSET))
        Wallpapers.apply(s, Slot.Chat(a), Choice.Of(Preset.MIDNIGHT))
        assertEquals("p:midnight", Wallpapers.forChat(s, a))
        assertEquals("p:sunset", Wallpapers.forChat(s, b))
        Wallpapers.apply(s, Slot.Chat(a), Choice.Plain)
        assertEquals("", Wallpapers.forChat(s, a))
        Wallpapers.apply(s, Slot.Chat(a), Choice.SameAsOthers)
        assertEquals("p:sunset", Wallpapers.forChat(s, a))
        Wallpapers.apply(s, Slot.Home, Choice.Of(Preset.FRESH))
        assertEquals("p:fresh", Wallpapers.spec(s, Slot.Home))
        assertEquals("p:sunset", Wallpapers.spec(s, Slot.AllChats))
    }

    @Test
    fun `all chats chosen from a chat resets the chats with their own`() {
        val s = store()
        val a = s.newContact("Anna"); val b = s.newContact("Bruno")
        Wallpapers.apply(s, Slot.Chat(a), Choice.Of(Preset.MIDNIGHT))
        Wallpapers.apply(s, Slot.Chat(b), Choice.Image(picture()))
        val img = Wallpapers.image(Wallpapers.forChat(s, b))!!
        Wallpapers.apply(s, Slot.AllChats, Choice.Of(Preset.CYBER_WAVE), alsoClearChats = true)
        assertEquals("p:cyber", Wallpapers.forChat(s, a))
        assertEquals("p:cyber", Wallpapers.forChat(s, b))
        assertNull("the image of the reset chat is deleted", Wallpapers.readImage(s, img))
    }

    @Test
    fun `an image is downscaled, encrypted and deleted when replaced`() {
        val s = store()
        val a = s.newContact("Anna")
        Wallpapers.apply(s, Slot.Chat(a), Choice.Image(picture()))
        val img = Wallpapers.image(Wallpapers.forChat(s, a))!!
        val jpeg = Wallpapers.readImage(s, img)!!
        val back = javax.imageio.ImageIO.read(jpeg.inputStream())
        assertEquals(2400, back.width)
        assertEquals(1200, back.height)
        // Stored encrypted: no stored file starts like a JPEG.
        assertTrue(storedFiles().isNotEmpty())
        assertFalse(storedFiles().any { f -> f.inputStream().use { it.readNBytes(3) }.contentEquals(jpeg.copyOf(3)) })
        Wallpapers.apply(s, Slot.Chat(a), Choice.Of(Preset.BLUE_WAVES))
        assertNull(Wallpapers.readImage(s, img))
    }

    @Test
    fun `deleting a contact removes its wallpaper and image`() {
        val s = store()
        val a = s.newContact("Anna")
        Wallpapers.apply(s, Slot.Chat(a), Choice.Image(picture(800, 600)))
        val img = Wallpapers.image(Wallpapers.forChat(s, a))!!
        assertNotNull(Wallpapers.readImage(s, img))
        s.deleteContact(a)
        assertNull(Wallpapers.spec(s, Slot.Chat(a)))
        assertNull(Wallpapers.readImage(s, img))
    }

    @Test
    fun `the presets are packaged`() {
        Preset.entries.forEach { p ->
            listOf(p.resource(true), p.resource(false), p.thumb).forEach { r ->
                val bytes = javaClass.classLoader.getResourceAsStream(r)!!.use { it.readBytes() }
                // Decoded the same way the chat screen does (Skia reads WebP).
                val img = org.jetbrains.skia.Image.makeFromEncoded(bytes)
                assertTrue(r, img.width > 0 && img.height > 0)
            }
        }
    }

    @Test
    fun `a malformed spec is ignored`() {
        assertNull(Wallpapers.image("i:only-ref"))
        assertNull(Wallpapers.image("i:ref:nothex"))
        assertNull(Wallpapers.image("p:midnight"))
    }
}
