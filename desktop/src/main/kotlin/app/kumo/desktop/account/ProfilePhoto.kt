package app.kumo.desktop.account

import app.kumo.desktop.peer.PeerWire
import org.apache.commons.imaging.Imaging
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * Profile photos, as the phones exchange them: a small JPEG (at most [PeerWire.PHOTO_PX] px and
 * [PeerWire.MAX_PHOTO_BYTES]). Images are DECODED only by Commons Imaging (pure Java), with the
 * size checked from the header first; what we keep and show is always our own re-encoding,
 * never the bytes a contact sent.
 */
object ProfilePhoto {
    private const val MAX_SOURCE_BYTES = 20L * 1024 * 1024
    private const val MAX_SOURCE_PIXELS = 50_000_000L
    /** A received photo is small: anything bigger than this is not one. */
    private const val MAX_RECEIVED_SIDE = 4_096

    /** A photo chosen by the user: center square, scaled down, compact JPEG. Null if not an image. */
    fun fromFile(file: File): ByteArray? = runCatching {
        if (!file.isFile || file.length() > MAX_SOURCE_BYTES) return null
        val bytes = file.readBytes()
        val dim = Imaging.getImageSize(bytes)
        if (dim.width <= 0 || dim.height <= 0 || dim.width.toLong() * dim.height > MAX_SOURCE_PIXELS) return null
        val img = Imaging.getBufferedImage(bytes)
        val side = minOf(img.width, img.height)
        compact(img.getSubimage((img.width - side) / 2, (img.height - side) / 2, side, side))
    }.getOrNull()

    /** A contact's photo from the wire: decoded safely and re-encoded by us. Null = refuse it. */
    fun fromReceived(bytes: ByteArray): ByteArray? = runCatching {
        if (bytes.isEmpty() || bytes.size > PeerWire.MAX_PHOTO_BYTES) return null
        val dim = Imaging.getImageSize(bytes)
        if (dim.width !in 1..MAX_RECEIVED_SIDE || dim.height !in 1..MAX_RECEIVED_SIDE) return null
        compact(Imaging.getBufferedImage(bytes))
    }.getOrNull()

    /** Our own stored JPEG, for display (decoded by the same safe decoder). */
    fun toImage(jpeg: ByteArray): BufferedImage? = runCatching {
        if (jpeg.size > PeerWire.MAX_PHOTO_BYTES) return null
        Imaging.getBufferedImage(jpeg)
    }.getOrNull()

    /** Scaled to [PeerWire.PHOTO_PX] on the long side, JPEG with lower quality until it fits. */
    fun compact(src: BufferedImage): ByteArray? {
        val s = minOf(1.0, PeerWire.PHOTO_PX.toDouble() / maxOf(src.width, src.height))
        val w = maxOf(1, (src.width * s).toInt()); val h = maxOf(1, (src.height * s).toInt())
        val rgb = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        rgb.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            color = Color.WHITE; fillRect(0, 0, w, h) // transparent areas become white, not black
            drawImage(src, 0, 0, w, h, null)
            dispose()
        }
        var quality = 0.85f
        while (true) {
            val out = jpeg(rgb, quality)
            if (out.size <= PeerWire.MAX_PHOTO_BYTES) return out
            if (quality <= 0.3f) return null
            quality -= 0.15f
        }
    }

    private fun jpeg(img: BufferedImage, quality: Float): ByteArray {
        // Otherwise ImageIO buffers the stream in a temporary FILE: photos never touch the disk in clear.
        ImageIO.setUseCache(false)
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        try {
            ImageIO.createImageOutputStream(out).use { ios ->
                writer.output = ios
                val p = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = quality }
                writer.write(null, IIOImage(img, null, null), p)
            }
        } finally {
            writer.dispose()
        }
        return out.toByteArray()
    }
}
