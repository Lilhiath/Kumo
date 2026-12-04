package com.example.tuio.net

/**
 * Adaptive playout buffer for call audio.
 *
 * Calls travel over TCP (Tor or direct): packets are never lost, but over Tor they arrive late and
 * in waves (pauses of hundreds of ms, then everything at once). A fixed small buffer runs dry at
 * every pause (choppy audio) and then has to throw voice away when the wave arrives.
 *
 * Here instead:
 * - each packet's network delay is measured against the sender's timeline (the audio duration
 *   received so far), and the reserve to keep ([targetMs]) follows how much that delay varies
 *   (95th percentile minus minimum over the last few seconds), plus a boost after every underrun
 *   that slowly fades;
 * - when the reserve grows beyond the target the caller plays slightly faster ([desiredSpeed]) and
 *   pauses are skipped; voice is dropped only above a hard ceiling;
 * - when it gets low the caller plays slightly slower, before running dry.
 *
 * Not thread-safe: the caller synchronizes. Times in milliseconds from any monotonic clock.
 */
internal class JitterBuffer(
    private val sampleRate: Int,
    /** Reserve to use until there are enough measurements (larger on Tor). */
    private val initialTargetMs: Int,
) {
    private val queue = ArrayDeque<ShortArray>()
    /** Samples in the queue (gaps count as [lastFrameSamples]). */
    private var queuedSamples = 0
    private var lastFrameSamples = sampleRate * 40 / 1000

    /** Sender timeline: ms of audio received so far (gaps included). */
    private var senderMs = 0.0
    /** Delay samples (arrival - sender timeline), circular. */
    private val delays = DoubleArray(WINDOW)
    private var delayCount = 0
    private var delayPos = 0

    private var boostMs = 0.0
    private var lastBoostDecayAt = -1L

    /** Waiting for the reserve to reach the target before playing. */
    var buffering = true
        private set

    var targetMs: Int = initialTargetMs
        private set

    private var speed = Speed.NORMAL

    // Statistics (debug log only).
    var droppedQuiet = 0; private set
    var droppedVoice = 0; private set

    val bufferedMs: Int get() = (queuedSamples * 1000L / sampleRate).toInt()
    val isEmpty: Boolean get() = queue.isEmpty()

    /**
     * A received packet: [missing] frames lost before it (sequence jump: the sender dropped them),
     * then [pcm]. [nowMs] = arrival time.
     */
    fun push(pcm: ShortArray, missing: Int, nowMs: Long) {
        decayBoost(nowMs)
        if (pcm.isNotEmpty()) lastFrameSamples = pcm.size
        // Network delay relative to the sender's timeline: only its variation matters.
        senderMs += missing * frameMs(lastFrameSamples)
        record(nowMs - senderMs)
        senderMs += frameMs(pcm.size)
        repeat(missing) { queue.addLast(GAP); queuedSamples += lastFrameSamples }
        queue.addLast(pcm)
        queuedSamples += pcm.size
        updateTarget()
        // Hard ceiling: beyond it the oldest audio goes, voice included (rare: a very long stall).
        while (bufferedMs > hardMaxMs() && queue.size > 1) { removeFirst(); droppedVoice++ }
    }

    /**
     * Next frame to play: real audio, [GAP] (lost frame, to conceal), or null (buffering, or the
     * queue ran dry: the caller conceals, then calls [rebuffer] if it lasts).
     */
    fun poll(): ShortArray? {
        if (buffering) {
            if (queue.isEmpty() || bufferedMs < targetMs) return null
            buffering = false
        }
        // Above the target: pauses are skipped (inaudible); the faster playback does the rest.
        while (queue.size > 1 && bufferedMs > targetMs + QUIET_SKIP_MARGIN_MS && isQuiet(queue.first())) {
            removeFirst(); droppedQuiet++
        }
        return if (queue.isEmpty()) null else removeFirst()
    }

    /** The queue stayed empty too long: wait for the reserve again, and keep a bigger one. */
    fun rebuffer(nowMs: Long) {
        buffering = true
        decayBoost(nowMs)
        boostMs = minOf(boostMs + UNDERRUN_BOOST_MS, MAX_BOOST_MS)
        updateTarget()
    }

    /**
     * Playback speed to use now (with hysteresis, so it doesn't flap): faster when the reserve is
     * well above the target (delay is shrunk without dropping voice), slower when it is about to
     * run dry.
     */
    fun desiredSpeed(): Float {
        val excess = bufferedMs - targetMs
        speed = when {
            buffering -> Speed.NORMAL
            excess > maxOf(FAST_MARGIN_MS, targetMs / 2) -> Speed.FAST
            speed == Speed.FAST && excess > NORMAL_MARGIN_MS -> Speed.FAST
            bufferedMs < targetMs * 4 / 10 -> Speed.SLOW
            speed == Speed.SLOW && bufferedMs < targetMs * 7 / 10 -> Speed.SLOW
            else -> Speed.NORMAL
        }
        return speed.factor
    }

    fun clear() {
        queue.clear(); queuedSamples = 0; buffering = true
    }

    private fun removeFirst(): ShortArray {
        val f = queue.removeFirst()
        queuedSamples -= if (f.isEmpty()) lastFrameSamples else f.size
        if (queuedSamples < 0) queuedSamples = 0
        return f
    }

    private fun record(delay: Double) {
        delays[delayPos] = delay
        delayPos = (delayPos + 1) % WINDOW
        if (delayCount < WINDOW) delayCount++
    }

    private fun updateTarget() {
        val jitter = if (delayCount < MIN_SAMPLES) {
            initialTargetMs.toDouble()
        } else {
            val sorted = delays.copyOf(delayCount).also { it.sort() }
            val p95 = sorted[((delayCount - 1) * 95) / 100]
            p95 - sorted[0] + SAFETY_MS
        }
        targetMs = (jitter + boostMs).toInt().coerceIn(MIN_TARGET_MS, MAX_TARGET_MS)
    }

    private fun decayBoost(nowMs: Long) {
        if (lastBoostDecayAt >= 0) {
            boostMs = maxOf(0.0, boostMs - (nowMs - lastBoostDecayAt) * BOOST_DECAY_PER_MS)
        }
        lastBoostDecayAt = nowMs
    }

    private fun hardMaxMs() = minOf(targetMs + HARD_MARGIN_MS, HARD_MAX_MS)

    private fun frameMs(samples: Int) = samples * 1000.0 / sampleRate

    private enum class Speed(val factor: Float) { SLOW(0.94f), NORMAL(1f), FAST(1.08f) }

    companion object {
        /** "Gap" placeholder: a lost frame, to conceal. */
        val GAP = ShortArray(0)
        /** Delay measurements kept (~4-6 s of audio). */
        private const val WINDOW = 100
        /** Measurements needed before trusting them instead of the initial target. */
        private const val MIN_SAMPLES = 20
        private const val SAFETY_MS = 30.0
        const val MIN_TARGET_MS = 60
        /** Beyond this, plus Tor's own latency, conversation gets too sluggish: stalls are concealed. */
        const val MAX_TARGET_MS = 800
        private const val UNDERRUN_BOOST_MS = 60.0
        private const val MAX_BOOST_MS = 400.0
        /** Boost fades by 10 ms per second without underruns. */
        private const val BOOST_DECAY_PER_MS = 0.01
        private const val QUIET_SKIP_MARGIN_MS = 120
        private const val FAST_MARGIN_MS = 80
        private const val NORMAL_MARGIN_MS = 20
        private const val HARD_MARGIN_MS = 800
        private const val HARD_MAX_MS = 2_000
        /** Average level below which a frame is a "pause" (about -40 dBFS). */
        private const val QUIET_LEVEL = 330

        /** Nearly silent frame (mean of absolute values). Gaps count as quiet. */
        fun isQuiet(pcm: ShortArray): Boolean {
            if (pcm.isEmpty()) return true
            var sum = 0L
            for (s in pcm) sum += kotlin.math.abs(s.toInt())
            return sum / pcm.size < QUIET_LEVEL
        }
    }
}
