import app.kumo.desktop.media.BytesSource
import app.kumo.desktop.media.Mp4
import app.kumo.desktop.media.Mp4Exception
import app.kumo.desktop.media.Sandbox
import app.kumo.desktop.media.VideoPlayback
import app.kumo.desktop.tor.NativeTools
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Videos (synthetic test clips: test pattern and a 440 Hz tone): MP4 handling in Kotlin, the
 * minimal decoder in its sandbox, and that the sandbox really keeps it away from files, network
 * and child processes.
 */
class VideoTest {
    private fun clip(name: String) = javaClass.getResourceAsStream("/video/$name")!!.readAllBytes()
    private val windows = System.getProperty("os.name").lowercase().startsWith("windows")

    private fun streamed(bytes: ByteArray): Pair<Mp4.Plan, ByteArray> {
        val src = BytesSource(bytes)
        val plan = Mp4.plan(src)
        val out = ByteArrayOutputStream()
        Mp4.stream(src, plan, out) { false }
        return plan to out.toByteArray()
    }

    private fun topTypes(b: ByteArray): List<String> {
        val out = mutableListOf<String>()
        var p = 0
        while (p + 8 <= b.size) {
            val size = ByteBuffer.wrap(b, p, 4).int.toLong() and 0xFFFFFFFFL
            out += String(b, p + 4, 4, Charsets.ISO_8859_1)
            p += size.toInt()
        }
        return out
    }

    /** Offsets of the stco entries (first track found, enough for the check). */
    private fun chunkOffsets(b: ByteArray): List<List<Long>> {
        val all = mutableListOf<List<Long>>()
        var i = 0
        while (true) {
            i = indexOf(b, "stco".toByteArray(), i)
            if (i < 0) return all
            val n = ByteBuffer.wrap(b, i + 8, 4).int
            all += (0 until n).map { k -> ByteBuffer.wrap(b, i + 12 + 4 * k, 4).int.toLong() and 0xFFFFFFFFL }
            i += 4
        }
    }

    private fun indexOf(b: ByteArray, pat: ByteArray, from: Int): Int {
        outer@ for (i in from..b.size - pat.size) { for (j in pat.indices) if (b[i + j] != pat[j]) continue@outer; return i }
        return -1
    }

    @Test
    fun `an index at the end is moved first with the chunk offsets fixed`() {
        val orig = clip("moov-at-end.mp4")
        assertEquals(listOf("ftyp", "free", "mdat", "moov"), topTypes(orig))
        val (plan, out) = streamed(orig)
        assertEquals(listOf("ftyp", "moov", "mdat"), topTypes(out))
        assertEquals(320, plan.info.width); assertEquals(240, plan.info.height)
        assertEquals(0, plan.info.rotation)
        assertTrue(plan.info.hasVideo && plan.info.hasAudio)
        assertTrue(plan.info.durationMs in 1900..2200, "duration ${plan.info.durationMs}")
        val before = chunkOffsets(orig); val after = chunkOffsets(out)
        assertEquals(before.map { it.size }, after.map { it.size })
        // Every chunk points at the same bytes as before.
        before.flatten().zip(after.flatten()).forEach { (o, n) ->
            assertTrue(orig.copyOfRange(o.toInt(), o.toInt() + 32).contentEquals(out.copyOfRange(n.toInt(), n.toInt() + 32)))
        }
    }

    @Test
    fun `a faststart file passes as it is and the rotation is read`() {
        val orig = clip("rotated-faststart.mp4")
        val (plan, out) = streamed(orig)
        assertTrue(orig.contentEquals(out))
        assertTrue(plan.info.rotation == 90 || plan.info.rotation == 270, "rotation ${plan.info.rotation}")
        assertEquals(240 to 320, plan.info.outputSize())
    }

    @Test
    fun `broken or hostile containers are refused before the decoder`() {
        assertFailsWith<Mp4Exception> { Mp4.plan(BytesSource(ByteArray(1000) { 7 })) }
        val orig = clip("moov-at-end.mp4")
        assertFailsWith<Mp4Exception> { Mp4.plan(BytesSource(orig.copyOf(orig.size - 100))) }
        // A chunk offset pointing outside the media data.
        val bad = orig.copyOf()
        val i = indexOf(bad, "stco".toByteArray(), 0)
        ByteBuffer.wrap(bad, i + 12, 4).putInt(5)
        assertFailsWith<Mp4Exception> { Mp4.plan(BytesSource(bad)) }
        // A box claiming more bytes than the file has.
        val huge = orig.copyOf()
        ByteBuffer.wrap(huge, 0, 4).putInt(Int.MAX_VALUE)
        assertFailsWith<Mp4Exception> { Mp4.plan(BytesSource(huge)) }
    }

    private fun decoder(): File {
        val d = NativeTools.decoder()
        assumeTrue("no decoder for this OS", d != null && Sandbox.unavailableReason() == null)
        return d!!
    }

    private fun run(exe: File, args: List<String>, input: ByteArray?, mitigations: Boolean = true): Pair<ByteArray, Int?> {
        val p = Sandbox.start(exe, args, mitigations)
        val feeder = Thread { runCatching { input?.let { p.stdin.write(it) } }; runCatching { p.stdin.close() } }.apply { start() }
        val out = p.stdout.readAllBytes()
        feeder.join(10_000)
        val code = p.waitFor(10_000)
        p.kill()
        return out to code
    }

    @Test
    fun `the sandboxed decoder turns the clip into frames and sound`() {
        val exe = decoder()
        val (_, stream) = streamed(clip("moov-at-end.mp4"))
        val (frames, code) = run(exe, listOf("-hide_banner", "-loglevel", "error", "-f", "mov", "-i", "pipe:0", "-map", "0:v:0",
            "-vf", "fps=30,scale=160:120,format=bgra", "-pix_fmt", "bgra", "-f", "rawvideo", "pipe:1"), stream)
        assertEquals(0, code)
        assertEquals(60, frames.size / (160 * 120 * 4))
        val (pcm, code2) = run(exe, listOf("-hide_banner", "-loglevel", "error", "-f", "mov", "-i", "pipe:0", "-map", "0:a:0",
            "-ac", "2", "-ar", "48000", "-acodec", "pcm_s16le", "-f", "s16le", "pipe:1"), stream)
        assertEquals(0, code2)
        assertTrue(pcm.size / 4 in 90_000..100_000, "samples ${pcm.size / 4}")
        assertTrue(pcm.any { it != 0.toByte() }, "silence")
    }

    @Test
    fun `the player plays the clip to the end`() {
        val exe = decoder()
        val p = VideoPlayback(exe, BytesSource(clip("moov-at-end.mp4")))
        p.open()
        val until = System.currentTimeMillis() + 20_000
        while (p.state.value != VideoPlayback.Ended && p.state.value !is VideoPlayback.Failed && System.currentTimeMillis() < until) Thread.sleep(50)
        assertEquals(VideoPlayback.Ended, p.state.value)
        assertNotNull(p.frame.value)
        assertTrue(p.positionMs.value >= 1900, "position ${p.positionMs.value}")
        p.close()
    }

    @Test
    fun `the Windows sandbox reads no user files, reaches no network, starts no programs`() {
        assumeTrue(windows)
        val sys = File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32")
        val dir = Files.createTempDirectory("kumo-sandbox").toFile()
        try {
            val secret = File(dir, "secret.txt").apply { writeText("kumo-secret-42") }
            // System tools need Win32k, so here only the AppContainer and the Job are tested
            // (the decoder also gets the mitigations). The same file read outside the sandbox
            // works, and inside it cmd runs and answers: the test would mean nothing otherwise.
            assertTrue(secret.readText().contains("kumo-secret-42"))
            val cmd = File(sys, "cmd.exe")
            assertTrue(String(run(cmd, listOf("/c", "echo", "sandbox-ok"), null, false).first).contains("sandbox-ok"), "cmd didn't run in the sandbox")
            val (typed, _) = run(cmd, listOf("/c", "type", secret.absolutePath), null, false)
            assertFalse(String(typed).contains("kumo-secret-42"), "the sandbox read a user file")
            val (wrote, _) = run(cmd, listOf("/c", "echo x>" + File(dir, "w.txt").absolutePath), null, false)
            assertFalse(File(dir, "w.txt").exists(), "the sandbox wrote a user file: ${String(wrote)}")
            // Child processes: cmd can't start another program.
            val (child, _) = run(cmd, listOf("/c", "whoami"), null, false)
            assertFalse(String(child).contains("\\"), "a child process ran: ${String(child)}")
            // Network: not even this computer (loopback), so no Internet either.
            assertTrue(String(run(File(sys, "curl.exe"), listOf("--version"), null, false).first).contains("curl"), "curl didn't run in the sandbox")
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                server.soTimeout = 4000
                val accepted = AtomicBoolean()
                val t = Thread { runCatching { server.accept().close(); accepted.set(true) } }.apply { start() }
                run(File(sys, "curl.exe"), listOf("-s", "-m", "3", "http://127.0.0.1:${server.localPort}/"), null, false)
                t.join(6000)
                assertFalse(accepted.get(), "the sandbox opened a connection")
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
