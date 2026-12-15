package com.example.tuio.data

import java.util.Base64

/**
 * Waveform of a voice note: [BARS] levels (0..255), Base64 in the message ("wf").
 *
 * It is computed by whoever RECORDS, from the microphone levels, and travels with the message:
 * the recipient only draws it and does not decode received audio just for a drawing. Voice notes
 * from older versions and audio files have none: plain progress bar until the user plays them,
 * then it is computed locally from the decoded audio (see VoiceTranscriber.waveform).
 */
object Waveform {
    const val BARS = 48

    /** Microphone levels sampled while recording (0..1, any number) → encoded waveform. */
    fun fromLevels(levels: List<Float>): String? {
        if (levels.isEmpty()) return null
        val bars = FloatArray(BARS) { i ->
            // Each bar = loudest sample in its slice of the recording.
            val from = i * levels.size / BARS
            val to = maxOf(from + 1, (i + 1) * levels.size / BARS).coerceAtMost(levels.size)
            var peak = 0f
            for (k in from until to) peak = maxOf(peak, levels[k].coerceIn(0f, 1f))
            peak
        }
        val max = bars.max().takeIf { it > 0f } ?: return encode(ByteArray(BARS))
        // Normalized to the loudest bar; square root so quiet speech is still visible.
        return encode(ByteArray(BARS) { i -> (kotlin.math.sqrt(bars[i] / max) * 255f).toInt().coerceIn(0, 255).toByte() })
    }

    /** Levels 0..1 to draw, or null if absent/invalid. */
    fun decode(encoded: String?): FloatArray? {
        val raw = bytes(encoded) ?: return null
        return FloatArray(BARS) { (raw[it].toInt() and 0xFF) / 255f }
    }

    /** Incoming value: accepted only if it is exactly [BARS] levels (re-encoded, nothing else kept). */
    fun clean(encoded: String?): String? = bytes(encoded)?.let(::encode)

    private fun bytes(encoded: String?): ByteArray? {
        if (encoded.isNullOrEmpty() || encoded.length > 96) return null
        return runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()?.takeIf { it.size == BARS }
    }

    private fun encode(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
}
