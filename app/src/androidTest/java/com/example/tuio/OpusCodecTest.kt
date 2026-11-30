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
 * Opus with the system codecs (on the phone/emulator): a synthetic "voice" encoded and decoded
 * must come back with the same duration and with sound (not silence), and the packets must be
 * much smaller than μ-law (which uses 1 byte per sample at 8 kHz).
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
            // At least 1.5 s of audio back (the codec has a small initial delay).
            assertTrue("campioni decodificati: $decodedSamples", decodedSamples >= c.sampleRate * 3 / 2)
            // It is not silence.
            assertTrue("energia media: ${energy / decodedSamples}", energy / decodedSamples > 500)
            // μ-law in 2 s: 16.000 byte. Opus a ~18 kbit/s: circa 4.500 byte.
            assertTrue("byte inviati: $sentBytes", sentBytes < 8_000)
        }
    }
}
