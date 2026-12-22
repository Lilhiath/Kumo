import app.kumo.desktop.call.CallAudio
import app.kumo.desktop.call.CallEngine
import app.kumo.desktop.call.CallHost
import app.kumo.desktop.call.CallState
import app.kumo.desktop.call.CallTransport
import app.kumo.desktop.call.CallWire
import app.kumo.desktop.call.EndReason
import app.kumo.desktop.call.OpusCodec
import app.kumo.desktop.call.Ulaw
import app.kumo.desktop.call.UlawCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

/** Desktop voice calls: the phone's wire format, and two engines talking to each other. */
class CallTest {
    private fun sine(n: Int, rate: Int, hz: Double = 440.0) = ShortArray(n) { (sin(2 * PI * hz * it / rate) * 8000).toInt().toShort() }

    @Test
    fun `Opus frames as the phone packs them`() {
        val codec = OpusCodec()
        val pcm = sine(960, 16_000) // 60 ms, as over Tor
        val packet = codec.encode(pcm)!!
        assertEquals("three 20 ms Opus packets", 3, packet[0].toInt())
        // Constant bitrate: every Opus packet the same size (sizes don't follow the speech).
        val sizes = OpusCodec.unpack(packet)!!.map { it.size }.toSet()
        assertEquals(1, sizes.size)
        val back = OpusCodec().decode(packet)!!
        assertEquals(960, back.size)
        assertNull(codec.decode(byteArrayOf(0)))
        assertNull(codec.decode(byteArrayOf(9, 0, 1, 5)))
        assertNull(codec.decode(byteArrayOf(1, 0, 5, 1, 2)))
        assertNull(codec.decode(packet + byteArrayOf(1)))
    }

    @Test
    fun `mu-law is the phone's`() {
        // Reference values of G.711 μ-law.
        assertEquals(0xFF.toByte(), Ulaw.encode(0))
        assertEquals(0x80.toByte(), Ulaw.encode(32767))
        assertEquals(0x00.toByte(), Ulaw.encode(-32768))
        for (s in listOf(-20000, -1000, -10, 0, 10, 1000, 20000)) {
            val d = Ulaw.decode(Ulaw.encode(s.toShort())).toInt()
            assertTrue("$s -> $d", kotlin.math.abs(d - s) <= maxOf(8, kotlin.math.abs(s) / 16))
        }
        assertNull(UlawCodec().decode(ByteArray(0)))
    }

    @Test
    fun `resampling and time-stretch keep lengths`() {
        val pcm = sine(960, 16_000)
        val up = CallAudio.upsample(pcm, 3)
        assertEquals(960 * 3 * 2, up.size)
        assertEquals(960, CallAudio.downsample(up, 3).size)
        assertEquals((960 / 1.08f).toInt(), CallAudio.stretch(pcm, 1.08f).size)
        assertEquals((960 / 0.94f).toInt(), CallAudio.stretch(pcm, 0.94f).size)
        assertEquals(960, CallAudio.stretch(pcm, 1f).size)
    }

    /** Two engines wired back to back: A's contact 1 is B, B's contact 2 is A. */
    private class Pair2(silenceTimeout: Long = 20_000L) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val notices = Collections.synchronizedList(mutableListOf<String>())
        val audioToB = AtomicInteger()
        /** A's next ENDs that get lost on the way (sent while the session drops). */
        val lostEndsFromA = AtomicInteger()
        /** Nothing goes through any more, both ways, though the session looks open. */
        @Volatile var cut = false
        var silencedB = false
        var bCanCall = true
        lateinit var a: CallEngine
        lateinit var b: CallEngine

        fun host(name: String, can: () -> Boolean = { true }, silenced: () -> Boolean = { false }) = object : CallHost {
            override fun canCall(contactId: Long) = can()
            override fun silenced() = silenced()
            override fun callNotice(contactId: Long, text: String, missed: Boolean) { notices += "$name:$text:$missed" }
        }

        /** A synthetic tone, never the microphone; nothing is played. */
        private var phase = 0L
        val media = app.kumo.desktop.call.CallMedia(
            source = { n -> ShortArray(n) { (sin(2 * PI * 440 * phase++ / 16_000) * 8000).toInt().toShort() } },
            playback = false, tones = false,
        )

        init {
            a = CallEngine(object : CallTransport {
                override fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean {
                    if (frame[0] == CallWire.CALL_AUDIO) audioToB.incrementAndGet()
                    if (cut) return true
                    if (frame[0] == CallWire.CALL_END && lostEndsFromA.getAndUpdate { maxOf(0, it - 1) } > 0) return true
                    b.onFrame(2, frame); return true
                }
                override fun isLinked(contactId: Long) = true
                override fun warmUp(contactId: Long) {}
            }, host("A"), scope, media, silenceTimeout)
            b = CallEngine(object : CallTransport {
                override fun sendCallFrame(contactId: Long, frame: ByteArray): Boolean { if (!cut) a.onFrame(1, frame); return true }
                override fun isLinked(contactId: Long) = true
                override fun warmUp(contactId: Long) {}
            }, host("B", { bCanCall }, { silencedB }), scope, media, silenceTimeout)
        }
    }

    private suspend fun CallEngine.waitFor(p: (CallState) -> Boolean) = withTimeout(10_000) { state.first(p) }

    @Test
    fun `a call rings, is answered, carries voice and ends on both sides`() = runBlocking<Unit> {
        val p = Pair2()
        try {
            p.a.start(1)
            p.b.waitFor { it is CallState.Incoming }
            p.a.waitFor { it is CallState.Outgoing && it.ringing }
            p.b.accept()
            val a = p.a.waitFor { it is CallState.Active } as CallState.Active
            p.b.waitFor { it is CallState.Active }
            assertEquals("Opus agreed", "opus", a.codec)
            // Voice flows (silence if this machine has no microphone: the pace is the same).
            withTimeout(5_000) { while (p.audioToB.get() < 5) kotlinx.coroutines.delay(50) }
            // B decoded A's tone (Opus both ways, through B's jitter buffer).
            withTimeout(5_000) { while ((p.b.audioStats()?.peak ?: 0) < 4000) kotlinx.coroutines.delay(50) }
            kotlinx.coroutines.delay(1_000)
            val stats = p.b.audioStats()!!
            assertEquals(stats.packetsIn, stats.decoded)
            // A sine of amplitude 8000: never saturated, RMS near 8000/sqrt(2) (Opus may overshoot
            // a little on the first attack).
            assertEquals(stats.toString(), 0L, stats.clipped)
            assertTrue(stats.toString(), stats.peak < 20_000 && stats.rms in 4_500..6_500)
            p.a.hangUp()
            assertEquals(EndReason.HANGUP, (p.b.waitFor { it is CallState.Ended } as CallState.Ended).reason)
            p.a.waitFor { it == CallState.Idle }
            assertTrue(p.notices.toString(), p.notices.any { it.startsWith("A:📞 Chiamata · 0:0") && it.endsWith(":false") })
            assertTrue(p.notices.toString(), p.notices.any { it.startsWith("B:📞 Chiamata · 0:0") })
        } finally {
            p.a.shutdown(); p.b.shutdown(); p.scope.cancel()
        }
    }

    @Test
    fun `a lost END is sent again, the other side does not stay in the call`() = runBlocking<Unit> {
        val p = Pair2()
        try {
            p.a.start(1)
            p.b.waitFor { it is CallState.Incoming }
            p.b.accept()
            p.a.waitFor { it is CallState.Active }
            p.b.waitFor { it is CallState.Active }
            // A hangs up while the session is dropping: its END never reaches B.
            p.lostEndsFromA.set(1)
            p.a.hangUp()
            p.a.waitFor { it is CallState.Ended }
            // B still sends voice; A answers it with the END again, well before any timeout.
            val ended = withTimeout(5_000) { p.b.state.first { it is CallState.Ended } } as CallState.Ended
            assertEquals(EndReason.HANGUP, ended.reason)
            assertEquals(0, p.lostEndsFromA.get())
        } finally {
            p.a.shutdown(); p.b.shutdown(); p.scope.cancel()
        }
    }

    @Test
    fun `a call with nothing arriving any more is closed as dropped`() = runBlocking<Unit> {
        val p = Pair2(silenceTimeout = 2_000)
        try {
            p.a.start(1)
            p.b.waitFor { it is CallState.Incoming }
            p.b.accept()
            p.a.waitFor { it is CallState.Active }
            p.b.waitFor { it is CallState.Active }
            // Voice flowing: the watchdog leaves the call alone.
            kotlinx.coroutines.delay(3_000)
            assertTrue(p.a.state.value is CallState.Active)
            assertTrue(p.b.state.value is CallState.Active)
            // The session dies without closing (no END, no link closed): both sides give up.
            p.cut = true
            assertEquals(EndReason.LOST, (p.a.waitFor { it is CallState.Ended } as CallState.Ended).reason)
            assertEquals(EndReason.LOST, (p.b.waitFor { it is CallState.Ended } as CallState.Ended).reason)
        } finally {
            p.a.shutdown(); p.b.shutdown(); p.scope.cancel()
        }
    }

    @Test
    fun `declined, not allowed and the empty Kumo`() = runBlocking<Unit> {
        val p = Pair2()
        try {
            p.a.start(1)
            p.b.waitFor { it is CallState.Incoming }
            p.b.decline()
            assertEquals(EndReason.DECLINED, (p.a.waitFor { it is CallState.Ended } as CallState.Ended).reason)
            p.a.waitFor { it == CallState.Idle }; p.b.waitFor { it == CallState.Idle }

            p.bCanCall = false
            p.a.start(1)
            assertEquals(EndReason.DECLINED, (p.a.waitFor { it is CallState.Ended } as CallState.Ended).reason)
            assertEquals(CallState.Idle, p.b.state.value)
            p.a.waitFor { it == CallState.Idle }

            // Anti-coercion PIN: nothing rings, the caller hears busy, the missed call is noted.
            p.bCanCall = true; p.silencedB = true
            p.a.start(1)
            assertEquals(EndReason.BUSY, (p.a.waitFor { it is CallState.Ended } as CallState.Ended).reason)
            assertEquals(CallState.Idle, p.b.state.value)
            assertTrue(p.notices.contains("B:${CallEngine.MISSED}:true"))
        } finally {
            p.a.shutdown(); p.b.shutdown(); p.scope.cancel()
        }
    }

    @Test
    fun `a second caller gets busy, the caller hanging up leaves a missed call`() = runBlocking<Unit> {
        val p = Pair2()
        try {
            p.a.start(1)
            p.b.waitFor { it is CallState.Incoming }
            // Someone else (contact 3) calls B meanwhile, as an old phone would (no codecs).
            val other = UUID.randomUUID().toString()
            p.b.onFrame(3, byteArrayOf(CallWire.CALL_OFFER) + JSONObject().put("id", other).toString().toByteArray())
            kotlinx.coroutines.delay(300)
            assertTrue(p.notices.contains("B:${CallEngine.MISSED}:true"))
            assertEquals(2L, (p.b.state.value as CallState.Incoming).contactId)
            // Signals with a bad id, or about another call, change nothing.
            p.b.onFrame(2, byteArrayOf(CallWire.CALL_END) + """{"id":"x","r":"hangup"}""".toByteArray())
            p.b.onFrame(2, byteArrayOf(CallWire.CALL_END) + JSONObject().put("id", other).put("r", "hangup").toString().toByteArray())
            kotlinx.coroutines.delay(300)
            assertTrue(p.b.state.value is CallState.Incoming)
            p.notices.clear()
            p.a.hangUp()
            p.b.waitFor { it is CallState.Ended }
            p.b.waitFor { it == CallState.Idle }
            assertTrue(p.notices.toString(), p.notices.contains("B:${CallEngine.MISSED}:true"))
            assertTrue(p.notices.toString(), p.notices.contains("A:📞 Chiamata senza risposta:false"))
        } finally {
            p.a.shutdown(); p.b.shutdown(); p.scope.cancel()
        }
    }

    @Test
    fun `an old phone without Opus gets mu-law`() = runBlocking<Unit> {
        val p = Pair2()
        try {
            val id = UUID.randomUUID().toString()
            p.b.onFrame(2, byteArrayOf(CallWire.CALL_OFFER) + JSONObject().put("id", id).toString().toByteArray())
            p.b.waitFor { it is CallState.Incoming }
            p.b.accept()
            assertEquals(UlawCodec.NAME, (p.b.waitFor { it is CallState.Active } as CallState.Active).codec)
            p.b.hangUp()
            p.b.waitFor { it == CallState.Idle }
        } finally {
            p.a.shutdown(); p.b.shutdown(); p.scope.cancel()
        }
    }
}
