package app.kumo.desktop.call

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import app.kumo.desktop.media.Sandbox
import app.kumo.desktop.t
import app.kumo.desktop.tor.NativeTools
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The two programs of a video call (built with FFmpeg, see tools/ffmpeg): [decoder] turns the
 * other side's video into pictures and always runs in the [Sandbox]; [camera] (null = none on this
 * build) captures and encodes this computer's camera. [testPattern]: a moving pattern instead of
 * the camera (tests; the system property kumo.camera.test=1).
 */
class VideoTools(val decoder: File, val camera: File?, val testPattern: Boolean = false) {
    companion object {
        /** null when this computer can't show video in calls (no decoder, or no sandbox for it). */
        fun system(): VideoTools? {
            val dec = NativeTools.videoDecoder() ?: return null
            if (Sandbox.unavailableReason() != null) return null
            return VideoTools(dec, NativeTools.camera(), testPattern = System.getProperty("kumo.camera.test") == "1")
        }
    }
}

/** A picture of the other side's video: [rotation] degrees clockwise to show it upright. */
class VideoPicture(val image: ImageBitmap, val width: Int, val height: Int, val rotation: Int)

/**
 * Video of a call on the computer, next to the voice ([CallAudio]) on the same encrypted channel,
 * the same on the wire as the phone's CallVideo:
 *  - pieces `[CALL_VIDEO][frame id hi][lo][index][count][data]` of frames
 *    `[1 = full][rotation/90][w hi][lo][h hi][lo][setup length hi][lo][setup][H.264]`;
 *  - after a lost or broken frame nothing is shown until the next full one, which is asked for
 *    (at most once a second);
 *  - always the phone's "through Tor" quality (320×240, 12 fps, 60–250 kbit/s): if the connection
 *    can't keep up, whole frames are dropped, the bit rate goes down and a full frame restarts the
 *    picture; it rises again little by little.
 *
 * The camera ([VideoTools.camera]) and the decoder ([VideoTools.decoder], in the sandbox) are
 * separate programs: the one that reads data from the network never sees the camera, and the
 * one with the camera never reads the network. Nothing is ever saved.
 */
class CallVideo(
    private val tools: VideoTools,
    private val send: (ByteArray) -> Boolean,
    /** Ask the other side for a full frame (after a loss). */
    private val askKeyFrame: () -> Unit,
    /** My camera actually started / stopped (the other side is told). */
    private val onSending: (Boolean) -> Unit,
) {
    @Volatile private var stopped = false

    private val _remote = MutableStateFlow<VideoPicture?>(null)
    /** The other side's video, null = none (yet, or their camera is off). */
    val remote: StateFlow<VideoPicture?> = _remote.asStateFlow()
    private val _local = MutableStateFlow<ImageBitmap?>(null)
    /** My camera, for my own small window (not mirrored: the UI mirrors it). */
    val local: StateFlow<ImageBitmap?> = _local.asStateFlow()
    private val _problem = MutableStateFlow<CameraProblem?>(null)
    /** Why my camera isn't working, null if it is (or is off). */
    val problem: StateFlow<CameraProblem?> = _problem.asStateFlow()

    // ============================================================ Camera and encoder

    private val lock = Any()
    private var cam: Process? = null
    private var camOut: OutputStream? = null
    private var running = false
    @Volatile private var bitrate = START_BITRATE
    @Volatile private var needKeyOut = false
    @Volatile private var lastDrop = 0L
    @Volatile private var lastRaise = 0L

    /** Camera on/off. */
    fun setCamera(on: Boolean) {
        synchronized(lock) {
            if (stopped) return
            if (!on) { stopCamera(); return }
            if (cam != null) return
            val exe = tools.camera ?: run { _problem.value = CameraProblem.NO_CAMERA; return }
            _problem.value = null
            val args = listOf(exe.absolutePath, "$WIDTH", "$HEIGHT", "$FPS", "$bitrate") + if (tools.testPattern) listOf("--test") else emptyList()
            val p = runCatching { ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD).start() }.getOrElse {
                _problem.value = CameraProblem.FAILED
                return
            }
            cam = p
            camOut = p.outputStream
            needKeyOut = false
            Thread({ readCamera(p) }, "kumo-video-cam").apply { isDaemon = true; start() }
        }
    }

    private fun stopCamera() {
        val p = cam ?: return
        cam = null
        runCatching { camOut?.write('Q'.code); camOut?.flush() }
        runCatching { camOut?.close() }
        camOut = null
        // It quits by itself on Q or when its input closes; forced if it takes too long.
        Thread({ if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly() }, "kumo-video-cam-stop").apply { isDaemon = true; start() }
        _local.value = null
        localRing.forEach { it.close() }
        localRing.clear()
        setRunning(false)
    }

    private fun command(bytes: ByteArray) {
        synchronized(lock) { runCatching { camOut?.write(bytes); camOut?.flush() } }
    }

    private fun setRunning(on: Boolean) {
        synchronized(lock) {
            if (running == on) return
            running = on
        }
        onSending(on)
    }

    private val localRing = ArrayDeque<Bitmap>()

    private fun readCamera(p: Process) {
        val input = DataInputStream(p.inputStream.buffered(1 shl 16))
        try {
            while (!stopped) {
                val type = input.read()
                if (type < 0) break
                val len = input.readInt()
                if (len < 0 || len > MAX_CAMERA_MESSAGE) break
                val payload = ByteArray(len)
                input.readFully(payload)
                if (cam !== p) break
                when (type.toChar()) {
                    'S' -> { _problem.value = null; setRunning(true) }
                    'V' -> if (len > 1) outFrame(payload[0].toInt() == 1, payload)
                    'P' -> if (len > 4) showLocal(payload)
                    'E' -> _problem.value = CameraProblem.of(String(payload, Charsets.US_ASCII))
                }
            }
        } catch (_: Exception) {
        }
        synchronized(lock) {
            if (cam === p) {
                cam = null
                runCatching { camOut?.close() }
                camOut = null
                _local.value = null
                if (_problem.value == null && !stopped) _problem.value = CameraProblem.BUSY
            }
        }
        setRunning(false)
        runCatching { p.destroyForcibly() }
    }

    private fun showLocal(payload: ByteArray) {
        val w = (payload[0].toInt() and 0xFF shl 8) or (payload[1].toInt() and 0xFF)
        val h = (payload[2].toInt() and 0xFF shl 8) or (payload[3].toInt() and 0xFF)
        if (w < 16 || h < 16 || payload.size != 4 + w * h * 4) return
        val bmp = bitmap(payload.copyOfRange(4, payload.size), w, h)
        _local.value = bmp.asComposeImageBitmap()
        synchronized(localRing) {
            localRing.addLast(bmp)
            while (localRing.size > 4) localRing.removeFirst().close()
        }
    }

    /** Encoded frame (payload = [key][H.264]): header added, into the send queue. */
    private fun outFrame(key: Boolean, payload: ByteArray) {
        if (needKeyOut && !key) return
        val data = payload.size - 1
        val size = FRAME_HEADER + data
        if (size > MAX_FRAME) { congested(); return }
        val f = ByteArray(size)
        f[0] = (if (key) 1 else 0).toByte()
        f[1] = 0 // a computer's camera is always upright
        f[2] = (WIDTH shr 8).toByte(); f[3] = WIDTH.toByte()
        f[4] = (HEIGHT shr 8).toByte(); f[5] = HEIGHT.toByte()
        // f[6..7] = 0: x264 puts the decoder setup (SPS/PPS) inside every full frame.
        System.arraycopy(payload, 1, f, FRAME_HEADER, data)
        if (!sendQueue.offer(f)) { congested(); return }
        if (key) needKeyOut = false
        adaptBitrate()
    }

    /** The connection can't keep up: frame dropped, lower quality, restart from a full frame. */
    private fun congested() {
        needKeyOut = true
        val now = System.currentTimeMillis()
        if (now - lastDrop > 500) {
            lastDrop = now
            bitrate = maxOf(MIN_BITRATE, bitrate * 7 / 10)
            setBitrate()
            command(byteArrayOf('K'.code.toByte()))
        }
    }

    /** Some seconds without drops: a bit more quality. */
    private fun adaptBitrate() {
        val now = System.currentTimeMillis()
        if (bitrate >= MAX_BITRATE || now - lastDrop < 4_000 || now - lastRaise < 4_000) return
        lastRaise = now
        bitrate = minOf(MAX_BITRATE, bitrate * 115 / 100)
        setBitrate()
    }

    private fun setBitrate() {
        val b = bitrate
        command(byteArrayOf('B'.code.toByte(), (b shr 24).toByte(), (b shr 16).toByte(), (b shr 8).toByte(), b.toByte()))
    }

    /** The other side lost a frame: next frame full. */
    fun requestKeyFrame() = command(byteArrayOf('K'.code.toByte()))

    // ============================================================ Sending

    private val sendQueue = ArrayBlockingQueue<ByteArray>(3)
    private var frameId = 0

    private val sendThread = Thread({
        while (!stopped) {
            val f = try { sendQueue.poll(200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break } ?: continue
            val count = (f.size + PIECE_SIZE - 1) / PIECE_SIZE
            frameId = (frameId + 1) and 0xFFFF
            for (idx in 0 until count) {
                val from = idx * PIECE_SIZE
                val len = minOf(PIECE_SIZE, f.size - from)
                val piece = ByteArray(PIECE_HEADER + len)
                piece[0] = CallWire.CALL_VIDEO
                piece[1] = (frameId shr 8).toByte(); piece[2] = frameId.toByte()
                piece[3] = idx.toByte(); piece[4] = count.toByte()
                System.arraycopy(f, from, piece, PIECE_HEADER, len)
                if (stopped || !runCatching { send(piece) }.getOrDefault(false)) break
            }
        }
    }, "kumo-video-send").apply { isDaemon = true }

    // ============================================================ Receiving

    private var curId = -1
    private var curCount = 0
    private var parts: Array<ByteArray?> = emptyArray()
    private var got = 0
    private var curSize = 0
    private var curDone = true
    @Volatile private var lastAsk = 0L
    @Volatile private var needKeyIn = true

    /** A piece of video from the other side (network thread). */
    @Synchronized
    fun onPacket(frame: ByteArray) {
        if (stopped || frame.size <= PIECE_HEADER) return
        val id = (frame[1].toInt() and 0xFF shl 8) or (frame[2].toInt() and 0xFF)
        val idx = frame[3].toInt() and 0xFF
        val count = frame[4].toInt() and 0xFF
        if (count == 0 || idx >= count || count > MAX_PIECES) return
        if (id != curId) {
            // An unfinished frame, or a whole frame missing (ids are consecutive on the wire):
            // what follows depends on it, so wait for a full frame.
            if (!curDone || (curId >= 0 && id != (curId + 1) and 0xFFFF)) lost()
            curId = id
            curCount = count
            parts = arrayOfNulls(count)
            got = 0
            curSize = 0
            curDone = false
        }
        if (curDone || count != curCount || parts[idx] != null) return
        val piece = frame.copyOfRange(PIECE_HEADER, frame.size)
        curSize += piece.size
        if (curSize > MAX_FRAME) {
            curDone = true
            lost()
            return
        }
        parts[idx] = piece
        if (++got < count) return
        curDone = true
        val whole = ByteArray(curSize)
        var pos = 0
        for (p in parts) { p!!.copyInto(whole, pos); pos += p.size }
        parts = emptyArray()
        decodeFrame(whole)
    }

    /** A frame was lost: skip until the next full one, asking for it (at most once a second). */
    private fun lost() {
        needKeyIn = true
        val now = System.currentTimeMillis()
        if (now - lastAsk > 1_000) {
            lastAsk = now
            runCatching { askKeyFrame() }
        }
    }

    /** The other side turned their camera off. */
    fun onRemoteCameraOff() {
        needKeyIn = true
        _remote.value = null
    }

    private val decodeQueue = LinkedBlockingQueue<ByteArray>(12)
    @Volatile private var rotation = 0

    private fun decodeFrame(f: ByteArray) {
        if (f.size <= FRAME_HEADER) return
        val key = f[0].toInt() and 1 != 0
        val w = (f[2].toInt() and 0xFF shl 8) or (f[3].toInt() and 0xFF)
        val h = (f[4].toInt() and 0xFF shl 8) or (f[5].toInt() and 0xFF)
        val cfgLen = (f[6].toInt() and 0xFF shl 8) or (f[7].toInt() and 0xFF)
        if (w !in 16..MAX_SIDE || h !in 16..MAX_SIDE || FRAME_HEADER + cfgLen >= f.size) return
        // Still waiting for a full frame: ask again (at most once a second). The first request
        // may have been skipped by that limit, and the picture would stay frozen until the
        // encoder's next periodic full frame.
        if (needKeyIn && !key) { lost(); return }
        // Full frame: decoder setup (SPS/PPS) right before the picture, as one access unit.
        val start = if (key) FRAME_HEADER else FRAME_HEADER + cfgLen
        val au = f.copyOfRange(start, f.size)
        if (!decodeQueue.offer(au)) { decodeQueue.clear(); lost(); return }
        rotation = (f[1].toInt() and 3) * 90
        if (key) needKeyIn = false
        ensureDecoder()
    }

    private var decoder: Sandbox.Proc? = null
    private val remoteRing = ArrayDeque<Bitmap>()

    @Synchronized private fun ensureDecoder() {
        if (stopped || decoder != null) return
        val p = runCatching { Sandbox.start(tools.decoder, emptyList()) }.getOrNull() ?: return
        decoder = p
        Thread({ feedDecoder(p) }, "kumo-video-feed").apply { isDaemon = true; start() }
        Thread({ readDecoder(p) }, "kumo-video-dec").apply { isDaemon = true; start() }
    }

    private fun feedDecoder(p: Sandbox.Proc) {
        val out = p.stdin
        try {
            while (!stopped && decoder === p) {
                val au = decodeQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val n = au.size
                out.write(byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()))
                out.write(au)
                out.flush()
            }
        } catch (_: Exception) {
        }
        decoderGone(p)
    }

    private fun readDecoder(p: Sandbox.Proc) {
        val input: InputStream = p.stdout
        val hdr = ByteArray(4)
        try {
            while (!stopped && decoder === p) {
                if (!readFully(input, hdr)) break
                val w = (hdr[0].toInt() and 0xFF shl 8) or (hdr[1].toInt() and 0xFF)
                val h = (hdr[2].toInt() and 0xFF shl 8) or (hdr[3].toInt() and 0xFF)
                if (w == 0 && h == 0) { lost(); continue }
                if (w !in 16..MAX_SIDE || h !in 16..MAX_SIDE) break
                val px = ByteArray(w * h * 4)
                if (!readFully(input, px)) break
                val bmp = bitmap(px, w, h)
                _remote.value = VideoPicture(bmp.asComposeImageBitmap(), w, h, rotation)
                remoteRing.addLast(bmp)
                while (remoteRing.size > 4) remoteRing.removeFirst().close()
            }
        } catch (_: Exception) {
        }
        decoderGone(p)
    }

    /** The decoder ended (or broke): a new one starts at the next full frame. */
    @Synchronized private fun decoderGone(p: Sandbox.Proc) {
        if (decoder !== p) return
        decoder = null
        p.kill()
        if (!stopped) lost()
    }

    // ============================================================ Start / end

    init {
        sendThread.start()
    }

    fun stop() {
        synchronized(lock) {
            if (stopped) return
            stopped = true
            stopCamera()
        }
        sendThread.interrupt()
        synchronized(this) {
            decoder?.kill()
            decoder = null
        }
        decodeQueue.clear()
        _remote.value = null
        _local.value = null
        _problem.value = null
    }

    companion object {
        private const val PIECE_HEADER = 5
        private const val FRAME_HEADER = 8
        /** Larger frames are dropped (a full frame at 320×240 is usually 5–15 KB). */
        private const val MAX_FRAME = 160_000
        private const val MAX_PIECES = 64
        private const val MAX_SIDE = 1920
        private const val MAX_CAMERA_MESSAGE = 4 shl 20
        /** The phone's quality over Tor (the computer always calls through Tor). */
        const val WIDTH = 320
        const val HEIGHT = 240
        const val FPS = 12
        private const val PIECE_SIZE = 4_096
        private const val START_BITRATE = 150_000
        private const val MIN_BITRATE = 60_000
        private const val MAX_BITRATE = 250_000

        private fun bitmap(bgra: ByteArray, w: Int, h: Int): Bitmap = Bitmap().apply {
            allocPixels(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
            installPixels(bgra)
            setImmutable()
        }

        private fun readFully(i: InputStream, b: ByteArray): Boolean {
            var o = 0
            while (o < b.size) {
                val n = i.read(b, o, b.size - o)
                if (n < 0) return false
                o += n
            }
            return true
        }
    }
}

/** Why the camera isn't sending. */
enum class CameraProblem {
    NO_CAMERA, DENIED, BUSY, FAILED;

    val text: String get() = when (this) {
        NO_CAMERA -> t("Nessuna fotocamera trovata su questo computer.")
        DENIED -> CameraAccess.block()?.let(CameraAccess::describe) ?: t("Kumo non ha il permesso di usare la fotocamera.")
        BUSY -> t("La fotocamera è usata da un'altra app oppure si è scollegata.")
        FAILED -> t("La fotocamera non si è avviata.")
    }

    companion object {
        fun of(code: String) = when {
            code == "nocamera" -> NO_CAMERA
            code == "denied" -> DENIED
            code == "busy" -> BUSY
            else -> FAILED
        }
    }
}
