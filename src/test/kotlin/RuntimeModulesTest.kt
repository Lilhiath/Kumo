import app.kumo.desktop.DpapiGuard
import com.example.tuio.crypto.Noise
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher

/**
 * What jdeps can't see: things loaded by name or by service lookup. Run by testTrimmedRuntime on a
 * runtime with exactly the packaged modules, so a missing one fails here and not on a user's computer.
 */
class RuntimeModulesTest {

    @Test
    fun `dates in the phone app's languages`() {
        val at = Date(1_797_595_200_000L) // 18 Dec 2026, 12:00 UTC
        fun short(l: Locale) = DateFormat.getDateInstance(DateFormat.SHORT, l).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(at)
        assertEquals("18/12/26", short(Locale.ITALIAN))
        assertEquals("18.12.26", short(Locale.GERMAN))
        assertEquals("18/12/2026", short(Locale.FRENCH))
    }

    @Test
    fun `crypto by name`() {
        // Noise's AEAD and hashes come from the JDK providers by name.
        Cipher.getInstance("ChaCha20-Poly1305")
        java.security.MessageDigest.getInstance("SHA-512")
        javax.crypto.Mac.getInstance("HmacSHA256")
        java.security.KeyFactory.getInstance("EC")
        check(Noise::class.java.name.isNotEmpty())
    }

    @Test
    fun `sqlcipher driver and native library`() {
        val dir = Files.createTempDirectory("kumo-rt").toFile()
        try {
            java.sql.DriverManager.getConnection("jdbc:sqlite:" + java.io.File(dir, "t.db").absolutePath).use { c ->
                c.createStatement().use { it.execute("create table t(x)") }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `windows key store through JNA`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val dir = Files.createTempDirectory("kumo-rt").toFile()
        try {
            // Only a throwaway file in a temp folder: the real key is never touched.
            val guard = DpapiGuard(java.io.File(dir, "k"))
            val key = ByteArray(32).also(java.security.SecureRandom()::nextBytes)
            guard.store(key)
            assertArrayEquals(key, guard.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `audio and images`() {
        javax.sound.sampled.AudioSystem.getAudioFileTypes()
        javax.imageio.ImageIO.getReaderFormatNames()
    }
}
