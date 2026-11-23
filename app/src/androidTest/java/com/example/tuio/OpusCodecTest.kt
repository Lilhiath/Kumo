package com.example.tuio

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.tuio.net.OpusCodec
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Opus con i codec di sistema (sul telefono/emulatore): una "voce" sintetica codificata e
 * decodificata deve tornare con la stessa durata e con il suono (non silenzio), e i pacchetti
 * devono essere molto più piccoli del μ-law (che usa 1 byte per campione a 8 kHz).
 */
@RunWith(AndroidJUnit4::class)
class OpusCodecTest {

    @Test
    fun encodesAndDecodesVoice() {
        assumeTrue("Opus non supportato su questo dispositivo", OpusCodec.supported)
        val codec = OpusCodec.create()
        assertNotNull(codec)
        codec!!.use { c ->
            var sentBytes = 0
            var decodedSamples = 0
            var energy = 0L
            var t = 0
            repeat(50) { // 2 secondi
                val pcm = ShortArray(c.frameSamples) {
                    val s = sin(2 * PI * 440 * t / c.sampleRate) * 8_000 + sin(2 * PI * 1_200 * t / c.sampleRate) * 3_000
                    t++
                    s.toInt().toShort()
                }
                val packet = c.encode(pcm) ?: return@repeat
                sentBytes += packet.size
                val back = c.decode(packet) ?: return@repeat
                decodedSamples += back.size
                for (s in back) energy += abs(s.toInt())
            }
            // Almeno 1,5 s di audio tornato indietro (il codec ha un piccolo ritardo iniziale).
            assertTrue("campioni decodificati: $decodedSamples", decodedSamples >= c.sampleRate * 3 / 2)
            // Non è silenzio.
            assertTrue("energia media: ${energy / decodedSamples}", energy / decodedSamples > 500)
            // μ-law in 2 s: 16.000 byte. Opus a ~18 kbit/s: circa 4.500 byte.
            assertTrue("byte inviati: $sentBytes", sentBytes < 8_000)
        }
    }
}
