package com.example.tuio

import com.example.tuio.net.CallAudio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Codec G.711 μ-law delle chiamate: codifica + decodifica deve restituire quasi lo stesso suono. */
class CallAudioTest {

    @Test
    fun ulawRoundTripStaysClose() {
        for (s in -32768..32767 step 37) {
            val back = CallAudio.ulawDecode(CallAudio.ulawEncode(s.toShort())).toInt()
            val expected = s.coerceIn(-32635, 32635)
            // μ-law: errore relativo ~ 3% (più grande sui suoni forti, minimo su quelli deboli).
            val tolerance = maxOf(16, abs(expected) / 16)
            assertTrue("campione $s → $back", abs(back - expected) <= tolerance)
        }
    }

    @Test
    fun silenceStaysSilent() {
        assertEquals(0, CallAudio.ulawDecode(CallAudio.ulawEncode(0)).toInt())
    }

    @Test
    fun quietDetection() {
        assertTrue(CallAudio.isQuiet(ShortArray(320)))
        assertTrue(CallAudio.isQuiet(ShortArray(320) { (if (it % 2 == 0) 100 else -100).toShort() }))
        assertTrue(!CallAudio.isQuiet(ShortArray(320) { (if (it % 2 == 0) 4000 else -4000).toShort() }))
    }

    @Test
    fun concealmentJoinsWithoutClicks() {
        val last = ShortArray(320) { (it * 37 % 2000 - 1000).toShort() }
        val c1 = CallAudio.concealFrame(last, 1, 5)!!
        val c2 = CallAudio.concealFrame(last, 2, 5)!!
        // 1° frame rovesciato: comincia dall'ultimo campione vero (giunzione continua).
        assertEquals(last.last().toInt(), c1.first().toInt())
        // La fine del 1° e l'inizio del 2° provengono dallo stesso campione (last[0]).
        assertTrue(abs(c1.last() - c2.first()) <= abs(last.first().toInt()) / 4 + 1)
    }

    @Test
    fun concealmentFadesToSilence() {
        val last = ShortArray(320) { 10_000 }
        val c1 = CallAudio.concealFrame(last, 1, 5)!!
        val c5 = CallAudio.concealFrame(last, 5, 5)!!
        assertTrue(c1.first() > c5.first())
        assertTrue(abs(c5.last().toInt()) < 100)        // arriva (quasi) a zero
        assertEquals(null, CallAudio.concealFrame(last, 6, 5)) // oltre: silenzio
        assertEquals(null, CallAudio.concealFrame(null, 1, 5))
    }

    @Test
    fun fadeInStartsFromConcealmentLevel() {
        val pcm = ShortArray(320) { 10_000 }
        CallAudio.fadeIn(pcm, 0.6f)
        assertEquals(6_000, pcm[0].toInt())
        assertEquals(10_000, pcm[100].toInt())
    }

    @Test
    fun signIsPreserved() {
        assertTrue(CallAudio.ulawDecode(CallAudio.ulawEncode(8000)) > 0)
        assertTrue(CallAudio.ulawDecode(CallAudio.ulawEncode(-8000)) < 0)
    }
}
