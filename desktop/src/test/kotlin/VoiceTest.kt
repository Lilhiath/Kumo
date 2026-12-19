import app.kumo.desktop.account.VoiceDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Random

/** Voice notes: the pure-Java decoder only ever fails with IOException on hostile input. */
class VoiceTest {
    private fun box(type: String, vararg payload: ByteArray): ByteArray {
        val body = payload.fold(ByteArray(0)) { acc, b -> acc + b }
        val size = 8 + body.size
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) + type.toByteArray() + body
    }

    private fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun rejects(bytes: ByteArray) {
        val r = runCatching { VoiceDecoder.decode(bytes) { _, _ -> true } }
        assertTrue("expected IOException, got ${r.exceptionOrNull() ?: "success"}", r.exceptionOrNull() is IOException)
    }

    @Test
    fun `sample tables claiming more entries than their box are refused before parsing`() {
        // stsz with a billion 4-byte entries in 12 bytes: the parser would allocate 4 GB.
        val stsz = box("stsz", u32(0), u32(0), u32(1_000_000_000))
        val evil = box("ftyp", "M4A ".toByteArray()) + box("moov", box("trak", box("mdia", box("minf", box("stbl", stsz)))))
        val e = runCatching { VoiceDecoder.checkMp4(evil) }.exceptionOrNull()
        assertTrue(e is IOException && "table" in e.message!!)
        rejects(evil)
        // Same with stco and stsc.
        for (t in listOf(box("stco", u32(0), u32(0x7fffffff)), box("stsc", u32(0), u32(5)))) {
            rejects(box("moov", box("trak", box("mdia", box("minf", box("stbl", t))))))
        }
    }

    @Test
    fun `boxes out of bounds, too deep or too many are refused`() {
        rejects(u32(1_000) + "moov".toByteArray() + ByteArray(8))                 // larger than the file
        rejects(u32(4) + "moov".toByteArray())                                    // smaller than its header
        var deep = box("stbl")
        repeat(20) { deep = box("trak", deep) }
        rejects(deep)
        rejects(ByteArray(8 * 5_000).also { b -> for (i in b.indices step 8) { b[i + 3] = 8; "free".toByteArray().copyInto(b, i + 4) } })
        rejects(ByteArray(VoiceDecoder.MAX_INPUT + 1))
    }

    @Test
    fun `random and truncated data never escapes as anything but IOException`() {
        val rnd = Random(42)
        repeat(300) {
            val b = ByteArray(rnd.nextInt(4_000)).also(rnd::nextBytes)
            // Half of them start like a plausible MP4, to get past the first checks.
            if (it % 2 == 0 && b.size > 16) box("ftyp", "M4A ".toByteArray()).copyInto(b)
            rejects(b)
        }
    }

    /**
     * A real voice note recorded by the phone (AAC in MP4), opt-in: KUMO_VOICE_SAMPLE = its path
     * (e.g. the one saved by PhoneInteropTest). Not kept in the repository: a recording may hold
     * real sound picked up by the microphone.
     */
    @Test
    fun `a phone voice note decodes to pcm`() {
        val sample = System.getenv("KUMO_VOICE_SAMPLE")?.let { java.io.File(it).readBytes() }
        assumeTrue(sample != null)
        val out = ByteArrayOutputStream()
        var rate = 0
        val seconds = VoiceDecoder.decode(sample!!) { f, pcm -> rate = f.sampleRate; out.write(pcm); true }
        assertTrue(seconds > 0.5)
        assertTrue(rate in 8_000..48_000)
        assertEquals(0, out.size() % 2)
        // Every truncation of a real file fails cleanly (or decodes a shorter sound).
        for (cut in listOf(10, 100, sample.size / 3, sample.size / 2, sample.size - 7)) {
            runCatching { VoiceDecoder.decode(sample.copyOf(cut)) { _, _ -> true } }.exceptionOrNull()?.let { assertTrue(it is IOException) }
        }
        // Corrupted bytes in the middle: same.
        val rnd = Random(7)
        repeat(50) {
            val bad = sample.copyOf()
            repeat(20) { bad[rnd.nextInt(bad.size)] = rnd.nextInt().toByte() }
            runCatching { VoiceDecoder.decode(bad) { _, _ -> true } }.exceptionOrNull()?.let { assertTrue("$it", it is IOException) }
        }
    }
}
