package app.kumo.desktop.call

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import kotlin.math.PI
import kotlin.math.sin

/**
 * Call sounds, synthesized (no files, nothing to decode): ringtone, ringback, busy, end and the
 * short beeps. One pattern at a time, on its own thread; a new one replaces the previous.
 */
class Tones(private val enabled: Boolean = true) {
    private val lock = Any()
    @Volatile private var job: Player? = null
    @Volatile private var current: String? = null

    /**
     * One playing pattern. Stopped by a flag and by stopping its line, not by Thread.interrupt():
     * SourceDataLine.write() waits for buffer space and swallows the interrupt, so the ringback
     * went on for its full minute after the other side had answered.
     */
    private class Player {
        @Volatile var stopped = false
        @Volatile var line: SourceDataLine? = null

        fun stop() {
            stopped = true
            line?.let { l -> runCatching { l.stop(); l.flush() } }
        }
    }

    /** Incoming call: loops until [stopRinging] or [maxMs]. */
    fun startRinging(maxMs: Long) = play("ring", maxMs) { tone(listOf(660.0 to 0.35, 880.0 to 0.35, 660.0 to 0.35, 880.0 to 0.35), 0.35) + silence(1.6) }

    /** Outgoing call, the other side is ringing: European ringback (425 Hz, 1 s on, 4 s off). */
    fun ringback() = play("ringback", RINGBACK_MAX_MS) { tone(listOf(425.0 to 1.0), 0.18) + silence(4.0) }

    fun connected() = play("beep", 0) { tone(listOf(880.0 to 0.12), 0.25) }

    fun callWaiting() = play("wait", 0) { tone(listOf(440.0 to 0.15), 0.25) + silence(0.15) + tone(listOf(440.0 to 0.15), 0.25) }

    /** End of a call I was in: busy tone for busy/declined, three falling beeps otherwise. */
    fun end(reason: EndReason) = when (reason) {
        EndReason.BUSY, EndReason.DECLINED -> play("end", 0) { (1..3).fold(ShortArray(0)) { a, _ -> a + tone(listOf(425.0 to 0.25), 0.18) + silence(0.25) } }
        else -> play("end", 0) { tone(listOf(880.0 to 0.12), 0.2) + silence(0.05) + tone(listOf(660.0 to 0.12), 0.2) + silence(0.05) + tone(listOf(440.0 to 0.18), 0.2) }
    }

    fun stopRinging() = synchronized(lock) { if (current == "ring" || current == "ringback") stopLocked() }

    fun stopAll() = synchronized(lock) { stopLocked() }

    fun close() = stopAll()

    private fun stopLocked() {
        job?.stop()
        job = null
        current = null
    }

    /** [loopMs] > 0: the pattern repeats for at most that long. */
    private fun play(name: String, loopMs: Long, pattern: () -> ShortArray) = synchronized(lock) {
        stopLocked()
        if (!enabled) return@synchronized
        current = name
        val p = Player()
        job = p
        Thread({
            val pcm = pattern()
            val bytes = ByteArray(pcm.size * 2).also { b -> for (i in pcm.indices) { b[2 * i] = pcm[i].toInt().toByte(); b[2 * i + 1] = (pcm[i].toInt() shr 8).toByte() } }
            val format = AudioFormat(RATE.toFloat(), 16, 1, true, false)
            if (p.stopped) return@Thread
            val line = runCatching { AudioSystem.getSourceDataLine(format).apply { open(format, RATE / 5 * 2) } }.getOrNull() ?: return@Thread
            try {
                // Published before start(): a stop() from now on halts this line at once.
                p.line = line
                if (p.stopped) return@Thread
                line.start()
                val until = System.currentTimeMillis() + loopMs
                do {
                    var at = 0
                    while (at < bytes.size && !p.stopped) {
                        val n = minOf(CHUNK, bytes.size - at)
                        line.write(bytes, at, n)
                        at += n
                    }
                } while (loopMs > 0 && System.currentTimeMillis() < until && !p.stopped)
                if (!p.stopped) line.drain()
            } catch (_: Exception) {
            } finally {
                runCatching { line.stop(); line.close() }
                synchronized(lock) { if (job === p) { job = null; current = null } }
            }
        }, "kumo-call-tone").apply { isDaemon = true; start() }
    }

    private fun silence(seconds: Double) = ShortArray((RATE * seconds).toInt())

    /** Sine tones in sequence, each with a 10 ms fade at both ends (no clicks). */
    private fun tone(parts: List<Pair<Double, Double>>, volume: Double): ShortArray {
        val out = ArrayList<Short>()
        for ((hz, seconds) in parts) {
            val n = (RATE * seconds).toInt()
            val fade = RATE / 100
            for (i in 0 until n) {
                val env = minOf(1.0, i.toDouble() / fade, (n - i).toDouble() / fade)
                out += (sin(2 * PI * hz * i / RATE) * env * volume * Short.MAX_VALUE).toInt().toShort()
            }
        }
        return out.toShortArray()
    }

    companion object {
        private const val RATE = 48_000
        private const val CHUNK = 4_800
        private const val RINGBACK_MAX_MS = 50_000L
    }
}
