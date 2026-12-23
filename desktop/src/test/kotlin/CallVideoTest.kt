import app.kumo.desktop.call.CallEngine
import app.kumo.desktop.call.CallHost
import app.kumo.desktop.call.CallMedia
import app.kumo.desktop.call.CallState
import app.kumo.desktop.call.CallTransport
import app.kumo.desktop.call.CallVideo
import app.kumo.desktop.call.CallWire
import app.kumo.desktop.call.VideoTools
import app.kumo.desktop.media.Sandbox
import app.kumo.desktop.tor.NativeTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

/**
 * Video calls on the computer: the camera program (a moving test pattern, never the real camera)
 * encodes, the pieces travel as on the wire, the decoder in the sandbox shows them on the other
 * side. Skipped when the video programs aren't built for this system.
 */
class CallVideoTest {
    private fun tools(): VideoTools? {
        val dec = NativeTools.videoDecoder() ?: return null
        val cam = NativeTools.camera() ?: return null
        if (Sandbox.unavailableReason() != null) return null
        return VideoTools(dec, cam, testPattern = true)
    }

    /** [label] names the step in the failure (the stack trace doesn't show it). */
    private fun <T : Any> waitFor(label: String = "", ms: Long = 20_000, what: () -> T?): T = runBlocking {
        kotlinx.coroutines.withTimeoutOrNull(ms) {
            var v = what()
            while (v == null) { kotlinx.coroutines.delay(50); v = what() }
            v
        } ?: throw AssertionError("timed out after $ms ms: $label")
    }

    @Test
    fun `the camera reaches the other side and a lost frame is recovered`() {
        val t = tools()
        assumeTrue("video programs not built here", t != null)
        lateinit var a: CallVideo
        lateinit var b: CallVideo
        val drop = AtomicBoolean(false)
        val asks = AtomicInteger()
        val sending = AtomicBoolean(false)
        val pieces = AtomicInteger()
        val droppedFrames: MutableSet<Int> = Collections.synchronizedSet(HashSet())
        a = CallVideo(t!!, send = { f ->
            assertEquals(CallWire.CALL_VIDEO, f[0])
            pieces.incrementAndGet()
            if (!drop.get()) b.onPacket(f)
            else droppedFrames += (f[1].toInt() and 0xFF shl 8) or (f[2].toInt() and 0xFF)
            true
        }, askKeyFrame = { b.requestKeyFrame() }, onSending = { sending.set(it) })
        b = CallVideo(t, send = { f -> a.onPacket(f); true }, askKeyFrame = { asks.incrementAndGet(); a.requestKeyFrame() }, onSending = {})
        try {
            a.setCamera(true)
            val first = waitFor("first picture") { b.remote.value }
            assertEquals(320, first.width)
            assertEquals(240, first.height)
            assertEquals(0, first.rotation)
            assertTrue("camera reported as sending", sending.get())
            assertNotNull("my own preview", waitFor("preview") { a.local.value })
            assertNull(a.problem.value)

            // A few frames never arrive: the other side asks for a full frame, and the picture
            // comes back (never a broken one in between).
            val before = asks.get()
            // Until whole frames are really lost: a busy computer's camera can send none for a while.
            drop.set(true)
            waitFor("frames dropped") { if (droppedFrames.size >= 3) true else null }
            drop.set(false)
            val stuck = b.remote.value
            waitFor("key frame asked") { if (asks.get() > before) true else null }
            val again = waitFor("picture back after the loss") { b.remote.value?.takeIf { it !== stuck } }
            assertEquals(320, again.width)

            // Camera off: no more pieces, and it says so.
            a.setCamera(false)
            waitFor("camera off") { if (!sending.get()) true else null }
            Thread.sleep(300)
            val n = pieces.get()
            Thread.sleep(800)
            assertEquals("nothing sent with the camera off", n, pieces.get())
            assertNull(a.local.value)
        } finally {
            a.stop()
            b.stop()
        }
    }

    @Test
    fun `bad pieces are ignored`() {
        val t = tools() ?: VideoTools(java.io.File("missing"), null)
        val v = CallVideo(t, send = { true }, askKeyFrame = {}, onSending = {})
        try {
            // Too short, index past count, count 0, count over the limit, a frame of garbage.
            v.onPacket(byteArrayOf(CallWire.CALL_VIDEO, 0, 1, 0))
            v.onPacket(byteArrayOf(CallWire.CALL_VIDEO, 0, 1, 5, 2, 9))
            v.onPacket(byteArrayOf(CallWire.CALL_VIDEO, 0, 1, 0, 0, 9))
            v.onPacket(byteArrayOf(CallWire.CALL_VIDEO, 0, 1, 0, 200.toByte(), 9))
            v.onPacket(byteArrayOf(CallWire.CALL_VIDEO, 0, 2, 0, 1) + ByteArray(40) { 0x55 })
            Thread.sleep(300)
            assertNull(v.remote.value)
        } finally {
            v.stop()
        }
    }

    /** Two engines back to back (A's contact 1 is B, B's contact 2 is A), recording the signals. */
    private class Pair2(video: VideoTools?) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val signals = Collections.synchronizedList(mutableListOf<String>())
        lateinit var a: CallEngine
        lateinit var b: CallEngine
        private var phase = 0L
        val media = CallMedia(
            source = { n -> ShortArray(n) { (sin(2 * PI * 440 * phase++ / 16_000) * 8000).toInt().toShort() } },
            playback = false, tones = false, video = video,
        )

        private fun host() = object : CallHost {
            override fun canCall(contactId: Long) = true
            override fun silenced() = false
            override fun callNotice(contactId: Long, text: String, missed: Boolean) {}
        }

        private fun log(from: String, f: ByteArray) {
            if (f[0] == CallWire.CALL_AUDIO || f[0] == CallWire.CALL_VIDEO) return
            signals += from + f[0] + ":" + String(f, 1, f.size - 1)
        }

        init {
            a = CallEngine(object : CallTransport {
                override fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean { log("A", frame); b.onFrame(2, frame); return true }
                override fun isLinked(contactId: Long) = true
                override fun warmUp(contactId: Long) {}
            }, host(), scope, media)
            b = CallEngine(object : CallTransport {
                override fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean { log("B", frame); a.onFrame(1, frame); return true }
                override fun isLinked(contactId: Long) = true
                override fun warmUp(contactId: Long) {}
            }, host(), scope, media)
        }

        fun close() { a.shutdown(); b.shutdown(); scope.cancel() }
    }

    private suspend fun CallEngine.waitState(p: (CallState) -> Boolean) = withTimeout(10_000) { state.first(p) }

    @Test
    fun `a video call between two computers`() = runBlocking<Unit> {
        val t = tools()
        assumeTrue("video programs not built here", t != null)
        val p = Pair2(t)
        try {
            p.a.start(1, video = true)
            val ring = p.b.waitState { it is CallState.Incoming } as CallState.Incoming
            assertTrue("rings as a video call", ring.video)
            val offer = JSONObject(p.signals.first { it.startsWith("A" + CallWire.CALL_OFFER) }.substringAfter(':'))
            assertEquals(1, offer.optInt("v"))
            assertEquals(1, offer.optInt("vc"))
            p.b.accept(withCamera = true)
            assertTrue((p.a.waitState { it is CallState.Active } as CallState.Active).video)
            assertTrue((p.b.waitState { it is CallState.Active } as CallState.Active).video)
            // Both cameras on: each side sees the other.
            val atA = waitFor { p.a.video.value?.remote?.value }
            val atB = waitFor { p.b.video.value?.remote?.value }
            assertEquals(320, atA.width)
            assertEquals(320, atB.width)
            waitFor { if (p.a.remoteCamera.value && p.b.remoteCamera.value) true else null }
            assertTrue(p.signals.any { it.startsWith("A" + CallWire.CALL_VIDEO_CTRL) && "\"on\":true" in it })

            // B turns the camera off: A is told and stops showing it.
            p.b.setCamera(false)
            waitFor { if (!p.a.remoteCamera.value) true else null }
            waitFor { if (p.a.video.value?.remote?.value == null) true else null }
            assertFalse(p.b.cameraSending.value)

            p.a.hangUp()
            p.b.waitState { it is CallState.Ended }
            p.a.waitState { it is CallState.Ended || it == CallState.Idle }
            assertNull(p.a.video.value)
            assertNull(p.b.video.value)
            assertFalse(p.a.cameraOn.value)
        } finally {
            p.close()
        }
    }

    @Test
    fun `without the video programs the call stays voice only`() = runBlocking<Unit> {
        val p = Pair2(null)
        try {
            p.a.start(1, video = true)
            val ring = p.b.waitState { it is CallState.Incoming } as CallState.Incoming
            assertFalse(ring.video)
            val offer = JSONObject(p.signals.first { it.startsWith("A" + CallWire.CALL_OFFER) }.substringAfter(':'))
            assertFalse(offer.has("v"))
            p.b.accept(withCamera = true)
            assertFalse((p.a.waitState { it is CallState.Active } as CallState.Active).video)
            assertNull(p.a.video.value)
            assertFalse(p.b.cameraOn.value)
            p.a.hangUp()
            p.b.waitState { it is CallState.Ended }
        } finally {
            p.close()
        }
    }

}
