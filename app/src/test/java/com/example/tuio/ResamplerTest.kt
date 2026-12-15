package com.example.tuio

import com.example.tuio.ui.chat.VoiceTranscriber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ResamplerTest {
    private fun run(inRate: Int, outRate: Int, input: ShortArray, chunk: Int): ShortArray {
        val out = ByteArrayOutputStream()
        val r = VoiceTranscriber.Resampler(inRate, outRate)
        input.toList().chunked(chunk).forEach { r.process(it.toShortArray(), out) }
        val bytes = ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(bytes.remaining()) { bytes.get(it) }
    }

    @Test
    fun `same rate keeps every sample, across chunks`() {
        val input = ShortArray(1000) { (it * 7).toShort() }
        val out = run(16_000, 16_000, input, chunk = 333)
        // The very last sample waits for the next chunk (interpolation needs one ahead).
        assertEquals(input.size - 1, out.size)
        assertEquals(input.dropLast(1), out.toList())
    }

    @Test
    fun `44100 to 16000 keeps duration and shape`() {
        val seconds = 2
        val input = ShortArray(44_100 * seconds) { (10_000 * kotlin.math.sin(2 * Math.PI * 440 * it / 44_100.0)).toInt().toShort() }
        val out = run(44_100, 16_000, input, chunk = 1024)
        assertTrue("got ${out.size}", kotlin.math.abs(out.size - 16_000 * seconds) <= 2)
        // Same sine sampled at 16 kHz (linear interpolation: small error).
        for (i in 0 until out.size step 97) {
            val expected = 10_000 * kotlin.math.sin(2 * Math.PI * 440 * i / 16_000.0)
            assertEquals(expected, out[i].toDouble(), 700.0)
        }
    }
}
