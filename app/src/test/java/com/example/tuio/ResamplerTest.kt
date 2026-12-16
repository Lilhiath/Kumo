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
        // Voice frequencies pass through the anti-aliasing filter untouched (only a tiny delay).
        assertEquals(10_000 / kotlin.math.sqrt(2.0), rms(out), 300.0)
    }

    @Test
    fun `44100 to 16000 removes tones above 8 kHz instead of folding them onto the voice`() {
        val input = ShortArray(44_100) { (10_000 * kotlin.math.sin(2 * Math.PI * 12_000 * it / 44_100.0)).toInt().toShort() }
        val out = run(44_100, 16_000, input, chunk = 1024)
        // Without the filter a 12 kHz tone becomes a loud 4 kHz one (rms ~7000).
        assertTrue("rms ${rms(out)}", rms(out) < 1_000)
    }

    /** Skips the first 50 ms (filter warm-up). */
    private fun rms(s: ShortArray): Double {
        val part = s.drop(800)
        return kotlin.math.sqrt(part.sumOf { it.toDouble() * it } / part.size)
    }
}
