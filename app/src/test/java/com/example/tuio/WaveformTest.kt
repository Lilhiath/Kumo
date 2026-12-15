package com.example.tuio

import com.example.tuio.data.Waveform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class WaveformTest {
    @Test
    fun `levels become exactly BARS normalized bars`() {
        val levels = List(300) { i -> if (i in 100..120) 0.5f else 0.05f }
        val bars = Waveform.decode(Waveform.fromLevels(levels))
        assertNotNull(bars)
        assertEquals(Waveform.BARS, bars!!.size)
        // The loudest slice is normalized to the top.
        assertEquals(1f, bars.max(), 0.001f)
        assertEquals(true, bars.min() > 0f)
    }

    @Test
    fun `short recordings still give a full waveform`() {
        val bars = Waveform.decode(Waveform.fromLevels(listOf(0.1f, 0.9f, 0.3f)))
        assertEquals(Waveform.BARS, bars!!.size)
    }

    @Test
    fun `silence is a flat waveform, no levels is none`() {
        assertEquals(0f, Waveform.decode(Waveform.fromLevels(List(50) { 0f }))!!.max(), 0f)
        assertNull(Waveform.fromLevels(emptyList()))
    }

    @Test
    fun `incoming values are accepted only with the exact size`() {
        val enc = Base64.getEncoder()
        assertNull(Waveform.clean(null))
        assertNull(Waveform.clean(""))
        assertNull(Waveform.clean("not base64 !!"))
        assertNull(Waveform.clean(enc.encodeToString(ByteArray(47))))
        assertNull(Waveform.clean(enc.encodeToString(ByteArray(49))))
        assertNull(Waveform.clean("A".repeat(200)))
        val ok = enc.encodeToString(ByteArray(48) { it.toByte() })
        assertEquals(ok, Waveform.clean(ok))
    }
}
