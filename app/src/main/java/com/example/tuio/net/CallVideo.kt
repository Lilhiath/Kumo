package com.example.tuio.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Size and rotation (degrees, clockwise to show it upright) of the video arriving from the contact. */
data class VideoFormat(val width: Int, val height: Int, val rotation: Int)

/**
 * Video of a call, next to the voice ([CallAudio]) on the same encrypted channel.
 *
 * Sending: CameraX frames (YUV) → H.264 hardware encoder → each encoded frame is split into pieces
 * (so the voice can pass in between) and sent as [PeerProtocol.CALL_VIDEO]. Small and light over
 * Tor (320×240, 12 fps, ~150 kbit/s), sharper on a direct connection (640×480, 24 fps). If the
 * connection can't keep up, whole frames are dropped, the bitrate goes down and a full frame
 * restarts the picture (it rises again little by little when things go well).
 *
 * Receiving: pieces reassembled → H.264 hardware decoder drawing straight onto the screen surface.
 * After a lost frame, everything is skipped until the next full frame (requested from the other
 * side), so no broken picture is ever shown.
 *
 * The camera works only while Kumo is on screen: in the background it pauses and the other person
 * sees the photo instead of the video. Nothing is ever saved.
 */
class CallVideo(
    private val context: Context,
    scope: CoroutineScope,
    private val send: (ByteArray) -> Boolean,
    direct: Boolean,
    /** Ask the other side for a full frame (after a loss). */
    private val askKeyFrame: () -> Unit,
    /** My camera actually started / stopped (the other side is told). */
    private val onSending: (Boolean) -> Unit,
    /** Video arriving from the contact (null = none yet / their camera is off). */
    private val remoteFormat: MutableStateFlow<VideoFormat?>,
) {
    @Volatile private var stopped = false

    // Quality depending on the route at the start of the call (kept for the whole call).
    private val targetSize = if (direct) Size(640, 480) else Size(320, 240)
    private val fps = if (direct) 24 else 12
    private val maxBitrate = if (direct) 1_200_000 else 250_000
    private val minBitrate = if (direct) 150_000 else 60_000
    private val pieceSize = if (direct) 16_000 else 4_096
    @Volatile private var bitrate = if (direct) 700_000 else 150_000

    // ============================================================ Camera (main thread only)

    private val main = Handler(Looper.getMainLooper())
    private val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private var provider: ProcessCameraProvider? = null
    private var providerRequested = false
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var boundFront: Boolean? = null
    private var wantOn = false
    private var wantFront = true
    private var visible = AppVisibility.foreground
    private var previewProvider: Preview.SurfaceProvider? = null
    private var running = false
    private var visibilityJob: Job? = null
    @Volatile private var targetRotation = Surface.ROTATION_0

    private val orientation = object : OrientationEventListener(context) {
        override fun onOrientationChanged(deg: Int) {
            if (deg == ORIENTATION_UNKNOWN) return
            val r = when ((deg + 45) / 90 % 4) {
                1 -> Surface.ROTATION_270
                2 -> Surface.ROTATION_180
                3 -> Surface.ROTATION_90
                else -> Surface.ROTATION_0
            }
            if (r != targetRotation) {
                targetRotation = r
                analysis?.targetRotation = r
            }
        }
    }

    /** Camera on/off and which one (front = selfie). Applied as soon as possible. */
    fun setCamera(on: Boolean, front: Boolean) = main.post {
        wantOn = on
        wantFront = front
        applyCamera()
    }

    /** Where to show my camera (small window); null = nowhere (call screen closed). */
    fun setLocalPreview(p: Preview.SurfaceProvider?) = main.post {
        previewProvider = p
        preview?.setSurfaceProvider(p)
    }

    private fun applyCamera() {
        val permitted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val run = wantOn && visible && !stopped && permitted
        if (!run) {
            if (boundFront != null) runCatching { provider?.unbindAll() }
            boundFront = null
            preview = null
            analysis = null
            orientation.disable()
            if (!stopped) owner.registry.currentState = Lifecycle.State.CREATED
            encodeExecutor.execute { stopEncoder() }
            setRunning(false)
            return
        }
        val p = provider ?: run {
            if (!providerRequested) {
                providerRequested = true
                val future = ProcessCameraProvider.getInstance(context)
                future.addListener({
                    provider = runCatching { future.get() }.getOrNull()
                    if (provider != null) applyCamera() else Log.w(TAG, "Fotocamera non disponibile")
                }, ContextCompat.getMainExecutor(context))
            }
            return
        }
        if (boundFront == wantFront) return
        runCatching { p.unbindAll() }
        val hasFront = runCatching { p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false)
        val hasBack = runCatching { p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false)
        val selector = when {
            wantFront && hasFront -> CameraSelector.DEFAULT_FRONT_CAMERA
            hasBack -> CameraSelector.DEFAULT_BACK_CAMERA
            hasFront -> CameraSelector.DEFAULT_FRONT_CAMERA
            else -> { setRunning(false); return }
        }
        val resolution = ResolutionSelector.Builder()
            .setResolutionStrategy(ResolutionStrategy(targetSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()
        val pv = Preview.Builder().build().also { it.setSurfaceProvider(previewProvider) }
        val an = ImageAnalysis.Builder()
            .setResolutionSelector(resolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setTargetRotation(targetRotation)
            .build()
            .also { it.setAnalyzer(encodeExecutor, ::onImage) }
        owner.registry.currentState = Lifecycle.State.RESUMED
        val ok = runCatching { p.bindToLifecycle(owner, selector, pv, an) }
            // Some cameras can't do both: the video is sent anyway, without my small preview.
            .recoverCatching { p.bindToLifecycle(owner, selector, an) }
            .onFailure { Log.w(TAG, "Fotocamera non avviata: ${it.javaClass.simpleName}") }
            .isSuccess
        if (!ok) { setRunning(false); return }
        preview = pv
        analysis = an
        boundFront = wantFront
        orientation.enable()
        // New camera: the other side needs a full frame to start over.
        forceKey = true
        setRunning(true)
    }

    private fun setRunning(on: Boolean) {
        if (running == on) return
        running = on
        onSending(on)
    }

    // ============================================================ Encoding (encode thread)

    private val encodeExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "kumo-video-enc") }
    private var encoder: MediaCodec? = null
    private var encW = 0
    private var encH = 0
    private var lastFrameNs = 0L
    @Volatile private var rotationDeg = 0
    @Volatile private var forceKey = false
    @Volatile private var needKeyOut = false
    @Volatile private var lastDrop = 0L
    private var lastRaise = 0L

    private fun onImage(img: ImageProxy) {
        img.use {
            if (stopped) return
            val ts = img.imageInfo.timestamp
            if (ts - lastFrameNs < 1_000_000_000L / fps * 8 / 10) return
            lastFrameNs = ts
            // Hardware encoders want sizes in multiples of 16: the edges are trimmed.
            val w = img.width and 15.inv()
            val h = img.height and 15.inv()
            if (w < 16 || h < 16) return
            if (encoder == null || w != encW || h != encH) {
                stopEncoder()
                if (!startEncoder(w, h)) return
            }
            val codec = encoder ?: return
            rotationDeg = img.imageInfo.rotationDegrees
            try {
                val idx = codec.dequeueInputBuffer(0)
                if (idx < 0) return
                val dst = codec.getInputImage(idx)
                if (dst == null) {
                    codec.queueInputBuffer(idx, 0, 0, ts / 1000, 0)
                    return
                }
                copyYuv(img, dst, w, h)
                if (forceKey) {
                    forceKey = false
                    codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                }
                codec.queueInputBuffer(idx, 0, w * h * 3 / 2, ts / 1000, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Encoder: ${e.javaClass.simpleName}")
                stopEncoder()
            }
        }
    }

    private fun startEncoder(w: Int, h: Int): Boolean {
        fun format(full: Boolean) = MediaFormat.createVideoFormat(MIME, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (full) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
        }
        val codec = runCatching { MediaCodec.createEncoderByType(MIME) }.getOrNull() ?: return false
        val ok = runCatching { codec.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
            .recoverCatching { codec.reset(); codec.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
            .mapCatching { codec.start() }
            .isSuccess
        if (!ok) {
            Log.w(TAG, "Encoder H.264 non avviato")
            runCatching { codec.release() }
            return false
        }
        encoder = codec
        encW = w
        encH = h
        needKeyOut = false
        Thread({ drainEncoder(codec, w, h) }, "kumo-video-out").start()
        return true
    }

    private fun stopEncoder() {
        val codec = encoder ?: return
        encoder = null
        // The output thread sees encoder != codec and leaves within ~20 ms.
        Thread.sleep(40)
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private fun drainEncoder(codec: MediaCodec, w: Int, h: Int) {
        val info = MediaCodec.BufferInfo()
        var config: ByteArray? = null
        while (encoder === codec && !stopped) {
            val i = try { codec.dequeueOutputBuffer(info, 20_000) } catch (_: Exception) { break }
            if (i < 0) continue
            try {
                val buf = codec.getOutputBuffer(i)
                if (buf != null && info.size > 0) {
                    val data = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(data, 0, info.size)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) config = data
                    else outFrame(codec, data, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0, config, w, h)
                }
                codec.releaseOutputBuffer(i, false)
            } catch (_: Exception) { break }
            adaptBitrate(codec)
        }
    }

    /** Encoded frame: header + (for full frames) the decoder setup + data, into the send queue. */
    private fun outFrame(codec: MediaCodec, data: ByteArray, key: Boolean, config: ByteArray?, w: Int, h: Int) {
        if (needKeyOut && !key) return
        val cfg = if (key) config ?: ByteArray(0) else ByteArray(0)
        val size = FRAME_HEADER + cfg.size + data.size
        if (size > MAX_FRAME) {
            congested(codec)
            return
        }
        val f = ByteArray(size)
        f[0] = (if (key) 1 else 0).toByte()
        f[1] = (rotationDeg / 90 and 3).toByte()
        f[2] = (w shr 8).toByte(); f[3] = w.toByte()
        f[4] = (h shr 8).toByte(); f[5] = h.toByte()
        f[6] = (cfg.size shr 8).toByte(); f[7] = cfg.size.toByte()
        System.arraycopy(cfg, 0, f, FRAME_HEADER, cfg.size)
        System.arraycopy(data, 0, f, FRAME_HEADER + cfg.size, data.size)
        if (!sendQueue.offer(f)) {
            congested(codec)
            return
        }
        if (key) needKeyOut = false
    }

    /** The connection can't keep up: frame dropped, lower quality, restart from a full frame. */
    private fun congested(codec: MediaCodec) {
        needKeyOut = true
        val now = System.currentTimeMillis()
        if (now - lastDrop > 500) {
            lastDrop = now
            bitrate = maxOf(minBitrate, bitrate * 7 / 10)
            setBitrate(codec)
            runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
        }
    }

    /** Some seconds without drops: a bit more quality. */
    private fun adaptBitrate(codec: MediaCodec) {
        val now = System.currentTimeMillis()
        if (bitrate >= maxBitrate || now - lastDrop < 4_000 || now - lastRaise < 4_000) return
        lastRaise = now
        bitrate = minOf(maxBitrate, bitrate * 115 / 100)
        setBitrate(codec)
    }

    private fun setBitrate(codec: MediaCodec) {
        runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate) }) }
    }

    /** The other side lost a frame: next frame full. */
    fun requestKeyFrame() {
        forceKey = true
    }

    // ============================================================ Sending (send thread)

    private val sendQueue = ArrayBlockingQueue<ByteArray>(3)
    private var frameId = 0

    private val sendThread = Thread({
        while (!stopped) {
            val f = try { sendQueue.poll(200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break } ?: continue
            val count = (f.size + pieceSize - 1) / pieceSize
            frameId = (frameId + 1) and 0xFFFF
            for (idx in 0 until count) {
                val from = idx * pieceSize
                val len = minOf(pieceSize, f.size - from)
                val piece = ByteArray(PIECE_HEADER + len)
                piece[0] = PeerProtocol.CALL_VIDEO
                piece[1] = (frameId shr 8).toByte(); piece[2] = frameId.toByte()
                piece[3] = idx.toByte(); piece[4] = count.toByte()
                System.arraycopy(f, from, piece, PIECE_HEADER, len)
                if (stopped || !send(piece)) break
            }
        }
    }, "kumo-video-send")

    // ============================================================ Receiving

    private var curId = -1
    private var curCount = 0
    private var parts: Array<ByteArray?> = emptyArray()
    private var got = 0
    private var curSize = 0
    private var curDone = true
    private var lastAsk = 0L

    /** A piece of video from the contact (network thread). */
    @Synchronized
    fun onPacket(frame: ByteArray) {
        if (stopped || frame.size <= PIECE_HEADER) return
        val id = (frame[1].toInt() and 0xFF shl 8) or (frame[2].toInt() and 0xFF)
        val idx = frame[3].toInt() and 0xFF
        val count = frame[4].toInt() and 0xFF
        if (count == 0 || idx >= count || count > MAX_PIECES) return
        if (id != curId) {
            if (!curDone) lost()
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
        if (!decodeQueue.offer(whole)) lost()
    }

    /** A frame was lost: skip until the next full one, asking for it (at most once a second). */
    private fun lost() {
        needKeyIn = true
        val now = System.currentTimeMillis()
        if (now - lastAsk > 1_000) {
            lastAsk = now
            askKeyFrame()
        }
    }

    /** Where to draw the contact's video (null = call screen closed). Waits for the switch. */
    fun setRemoteSurface(surface: Surface?) {
        if (stopped) return
        val done = CountDownLatch(1)
        decodeQueue.clear()
        decodeQueue.offer(SurfaceCmd(surface, done))
        runCatching { done.await(500, TimeUnit.MILLISECONDS) }
    }

    /** The contact turned their camera off. */
    fun onRemoteCameraOff() {
        needKeyIn = true
        remoteFormat.value = null
    }

    private class SurfaceCmd(val surface: Surface?, val done: CountDownLatch)

    private val decodeQueue = LinkedBlockingQueue<Any>(12)
    @Volatile private var needKeyIn = true
    private var decoder: MediaCodec? = null
    private var decW = 0
    private var decH = 0
    private var surface: Surface? = null

    private val decodeThread = Thread({
        val info = MediaCodec.BufferInfo()
        while (!stopped) {
            val item = try { decodeQueue.poll(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break }
            when (item) {
                is SurfaceCmd -> {
                    releaseDecoder()
                    surface = item.surface
                    item.done.countDown()
                    if (surface != null) {
                        needKeyIn = true
                        lastAsk = 0
                        lost()
                    }
                }
                is ByteArray -> runCatching { decode(item) }.onFailure {
                    Log.w(TAG, "Decoder: ${it.javaClass.simpleName}")
                    releaseDecoder()
                    lost()
                }
            }
            val d = decoder ?: continue
            try {
                while (true) {
                    val i = d.dequeueOutputBuffer(info, 0)
                    if (i >= 0) d.releaseOutputBuffer(i, true)
                    else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) break
                }
            } catch (_: Exception) {
                releaseDecoder()
                lost()
            }
        }
        releaseDecoder()
    }, "kumo-video-dec")

    private fun decode(f: ByteArray) {
        if (f.size <= FRAME_HEADER) return
        val key = f[0].toInt() and 1 != 0
        val rotation = (f[1].toInt() and 3) * 90
        val w = (f[2].toInt() and 0xFF shl 8) or (f[3].toInt() and 0xFF)
        val h = (f[4].toInt() and 0xFF shl 8) or (f[5].toInt() and 0xFF)
        val cfgLen = (f[6].toInt() and 0xFF shl 8) or (f[7].toInt() and 0xFF)
        if (w !in 16..MAX_SIDE || h !in 16..MAX_SIDE || FRAME_HEADER + cfgLen >= f.size) return
        val out = surface ?: return
        // Still waiting for a full frame: ask again (at most once a second). The first request
        // may have been skipped by that limit, and the picture would stay frozen until the
        // encoder's next periodic full frame.
        if (needKeyIn && !key) { lost(); return }
        var d = decoder
        if (key && (d == null || w != decW || h != decH)) {
            releaseDecoder()
            d = MediaCodec.createDecoderByType(MIME)
            val format = MediaFormat.createVideoFormat(MIME, w, h).apply {
                if (android.os.Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            try {
                d.configure(format, out, null, 0)
                d.start()
            } catch (e: Exception) {
                runCatching { d.release() }
                throw e
            }
            decoder = d
            decW = w
            decH = h
        }
        if (d == null) return
        val idx = d.dequeueInputBuffer(10_000)
        if (idx < 0) { lost(); return }
        val buf = d.getInputBuffer(idx) ?: return
        buf.clear()
        // Full frame: decoder setup (SPS/PPS) right before the picture, in the same buffer.
        val start = if (key) FRAME_HEADER else FRAME_HEADER + cfgLen
        val len = f.size - start
        if (len > buf.remaining()) {
            d.queueInputBuffer(idx, 0, 0, System.nanoTime() / 1000, 0)
            lost()
            return
        }
        buf.put(f, start, len)
        d.queueInputBuffer(idx, 0, len, System.nanoTime() / 1000, 0)
        if (key) needKeyIn = false
        val fmt = VideoFormat(w, h, rotation)
        if (remoteFormat.value != fmt) remoteFormat.value = fmt
    }

    private fun releaseDecoder() {
        val d = decoder ?: return
        decoder = null
        runCatching { d.stop() }
        runCatching { d.release() }
    }

    // ============================================================ Start / end

    init {
        main.post { owner.registry.currentState = Lifecycle.State.CREATED }
        visibilityJob = scope.launch(Dispatchers.Main) {
            AppVisibility.visible.collect { v ->
                visible = v
                applyCamera()
            }
        }
        decodeThread.start()
        sendThread.start()
    }

    fun stop() {
        if (stopped) return
        stopped = true
        visibilityJob?.cancel()
        main.post {
            runCatching { provider?.unbindAll() }
            orientation.disable()
            owner.registry.currentState = Lifecycle.State.DESTROYED
            preview = null
            analysis = null
        }
        encodeExecutor.execute { stopEncoder() }
        encodeExecutor.shutdown()
        decodeThread.interrupt()
        sendThread.interrupt()
        remoteFormat.value = null
    }

    private fun copyYuv(src: ImageProxy, dst: Image, w: Int, h: Int) {
        val sp = src.planes
        val dp = dst.planes
        for (p in 0 until 3) {
            val pw = if (p == 0) w else w / 2
            val ph = if (p == 0) h else h / 2
            val s = sp[p].buffer
            val d = dp[p].buffer
            val sRow = sp[p].rowStride
            val sPix = sp[p].pixelStride
            val dRow = dp[p].rowStride
            val dPix = dp[p].pixelStride
            if (sPix == 1 && dPix == 1) {
                val row = ByteArray(pw)
                for (y in 0 until ph) {
                    s.position(y * sRow); s.get(row, 0, pw)
                    d.position(y * dRow); d.put(row, 0, pw)
                }
            } else {
                for (y in 0 until ph) {
                    var si = y * sRow
                    var di = y * dRow
                    repeat(pw) {
                        d.put(di, s.get(si))
                        si += sPix
                        di += dPix
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "CallVideo"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val PIECE_HEADER = 5
        private const val FRAME_HEADER = 8
        /** Larger frames are dropped (a full frame at 640×480 is usually 20–40 KB). */
        private const val MAX_FRAME = 160_000
        private const val MAX_PIECES = 64
        private const val MAX_SIDE = 1920

        /** This phone has an H.264 encoder and decoder (in practice all of them). */
        val supported: Boolean by lazy {
            runCatching {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                val types = { enc: Boolean -> infos.any { it.isEncoder == enc && it.supportedTypes.any { t -> t.equals(MIME, true) } } }
                types(true) && types(false)
            }.getOrDefault(false)
        }

        fun hasCamera(context: Context): Boolean =
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }
}
