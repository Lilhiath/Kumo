package com.example.tuio

import com.example.tuio.net.OpusCodec
import com.example.tuio.net.UlawCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parti dei codec della voce verificabili senza i codec di sistema. */
class VoiceCodecTest {

    @Test
    fun opusPacketsRoundTrip() {
        val a = ByteArray(40) { it.toByte() }
        val b = ByteArray(3) { 9 }
        val packed = OpusCodec.pack(listOf(a, b))
        val back = OpusCodec.unpack(packed)!!
        assertEquals(2, back.size)
        assertArrayEquals(a, back[0])
        assertArrayEquals(b, back[1])
    }

    @Test
    fun malformedOpusPacketsAreRejected() {
        assertNull(OpusCodec.unpack(ByteArray(0)))
        assertNull(OpusCodec.unpack(byteArrayOf(0)))                  // nessun pacchetto
        assertNull(OpusCodec.unpack(byteArrayOf(1, 0, 10, 1, 2)))     // lunghezza oltre la fine
        assertNull(OpusCodec.unpack(byteArrayOf(1, 0, 1, 7, 99)))     // byte in più in fondo
        assertNull(OpusCodec.unpack(byteArrayOf(50, 0, 1, 7)))        // troppi pacchetti
    }

    @Test
    fun resampleKeepsDurationAndShape() {
        val pcm48 = ShortArray(1920) { (it % 100).toShort() }        // 40 ms a 48 kHz
        val pcm16 = OpusCodec.resample(pcm48, 48_000, 16_000)
        assertEquals(640, pcm16.size)                                // 40 ms a 16 kHz
        assertTrue(pcm16.all { it in 0..99 })
        val same = ShortArray(10) { it.toShort() }
        assertArrayEquals(same, OpusCodec.resample(same, 16_000, 16_000))
    }

    @Test
    fun ulawRoundTripIsClose() {
        val c = UlawCodec()
        val pcm = ShortArray(c.frameSamples) { ((it - 160) * 150).toShort() }
        val back = c.decode(c.encode(pcm))!!
        assertEquals(pcm.size, back.size)
        for (i in pcm.indices) assertTrue(kotlin.math.abs(pcm[i] - back[i]) <= 1_100)
    }
}
