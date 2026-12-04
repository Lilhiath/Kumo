package com.example.tuio.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JitterBufferTest {
    private val rate = 16_000
    private val frame40 = rate * 40 / 1000

    private fun voice(n: Int = frame40) = ShortArray(n) { (if (it % 2 == 0) 4000 else -4000).toShort() }
    private fun quiet(n: Int = frame40) = ShortArray(n)

    /** Playback consuming [frames] frames. */
    private fun JitterBuffer.play(frames: Int) = repeat(frames) { poll() }

    @Test
    fun steadyNetworkKeepsSmallReserve() {
        val jb = JitterBuffer(rate, initialTargetMs = 120)
        var t = 0L
        repeat(150) { i ->
            jb.push(voice(), 0, t + (i % 3) * 5)   // ±10 ms of jitter
            jb.poll()
            t += 40
        }
        assertTrue("target ${jb.targetMs}", jb.targetMs <= 80)
    }

    @Test
    fun torWavesGrowTheReserve() {
        val jb = JitterBuffer(rate, initialTargetMs = 120)
        // Tor: nothing for ~480 ms, then 12 packets (480 ms of voice) all at once.
        var t = 0L
        repeat(10) {
            t += 480
            repeat(12) { jb.push(voice(), 0, t) }
            jb.play(12)
        }
        assertTrue("target ${jb.targetMs}", jb.targetMs in 450..600)
    }

    @Test
    fun waitsForTheReserveBeforePlaying() {
        val jb = JitterBuffer(rate, initialTargetMs = 300)
        repeat(7) { jb.push(voice(), 0, it * 40L) }   // 280 ms < 300
        assertNull(jb.poll())
        assertTrue(jb.buffering)
        jb.push(voice(), 0, 280)                      // 320 ms
        assertTrue(jb.poll()!!.isNotEmpty())
        assertTrue(!jb.buffering)
    }

    @Test
    fun backlogSpeedsUpAndSkipsPausesNotVoice() {
        val jb = JitterBuffer(rate, initialTargetMs = 60)
        // Regular network, but playback stalled for a moment: 600 ms piled up, voice and pauses.
        repeat(15) { i -> jb.push(if (i % 2 == 0) voice() else quiet(), 0, i * 40L) }
        assertTrue(jb.poll()!!.isNotEmpty())
        assertTrue(jb.poll()!!.isNotEmpty())           // the pause in between was skipped
        assertEquals(1.08f, jb.desiredSpeed())
        assertTrue(jb.droppedQuiet > 0)
        assertEquals(0, jb.droppedVoice)
    }

    @Test
    fun speedReturnsToNormalWithHysteresis() {
        val jb = JitterBuffer(rate, initialTargetMs = 120)
        repeat(12) { jb.push(voice(), 0, 0) }          // 480 ms, target 120
        jb.poll()
        assertEquals(1.08f, jb.desiredSpeed())
        while (jb.bufferedMs > 130) jb.poll()          // back near the target
        assertEquals(1f, jb.desiredSpeed())
    }

    @Test
    fun hardCeilingDropsOldestVoice() {
        val jb = JitterBuffer(rate, initialTargetMs = 120)
        repeat(100) { jb.push(voice(), 0, 0) }         // 4 s at once
        assertTrue("buffered ${jb.bufferedMs}", jb.bufferedMs <= 2_000)
        assertTrue(jb.droppedVoice > 0)
    }

    @Test
    fun underrunRaisesTheTargetThenItFades() {
        val jb = JitterBuffer(rate, initialTargetMs = 120)
        val before = jb.targetMs
        jb.rebuffer(0)
        jb.rebuffer(0)
        val boosted = jb.targetMs
        assertEquals(before + 120, boosted)
        jb.rebuffer(60_000)                            // a minute later: boost faded, +60 only
        assertEquals(before + 60, jb.targetMs)
    }

    @Test
    fun missingFramesBecomeGaps() {
        val jb = JitterBuffer(rate, initialTargetMs = 60)
        jb.push(voice(), 0, 0)
        jb.push(voice(), 2, 120)                        // two lost before this one
        assertEquals(160, jb.bufferedMs)
        assertTrue(jb.poll()!!.isNotEmpty())
        assertTrue(jb.poll()!!.isEmpty())              // gap
        assertTrue(jb.poll()!!.isEmpty())              // gap
        assertTrue(jb.poll()!!.isNotEmpty())
    }

    @Test
    fun variableFrameLengthsAreMeasuredInTime() {
        val jb = JitterBuffer(rate, initialTargetMs = 60)
        val frame60 = rate * 60 / 1000
        var t = 0L
        repeat(150) { jb.push(voice(frame60), 0, t); jb.poll(); t += 60 }
        assertTrue("target ${jb.targetMs}", jb.targetMs <= 80)
    }
}
