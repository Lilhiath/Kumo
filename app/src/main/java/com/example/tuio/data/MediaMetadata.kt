package com.example.tuio.data

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Toglie dalle foto e dai video i metadati che possono rivelare chi sei o dove sei:
 * posizione GPS, modello e numero di serie del telefono, data e ora dello scatto, programmi usati,
 * commenti, miniature nascoste. Si fa PRIMA che il file entri nell'archivio cifrato, quindi non
 * parte mai nulla di tutto questo.
 *
 * - JPEG: via i blocchi EXIF/XMP/IPTC/commenti; resta solo l'orientamento (altrimenti le foto
 *   verticali apparirebbero ruotate). Nessuna ricompressione: qualità identica.
 * - PNG / WebP: via i blocchi di testo, EXIF e XMP.
 * - HEIC / HEIF / AVIF: ricodificate in JPEG (i loro metadati sono annidati nel contenitore).
 * - Video MP4 / MOV / 3GP: la posizione (©xyz e ISO 6709) viene cancellata dai metadati.
 * Se un file è malformato si copia com'è dal punto in cui non si riesce più a interpretarlo.
 */
object MediaMetadata {

    /** Tipo e nome finali (le HEIC diventano JPEG). */
    class Result(val mime: String, val name: String)

    fun copyStripped(mime: String, name: String, input: InputStream, out: OutputStream, maxSize: Long): Result = when (mime.lowercase()) {
        "image/jpeg", "image/jpg" -> { jpeg(input, out); Result(mime, name) }
        "image/png" -> { png(input, out); Result(mime, name) }
        "image/webp" -> { webp(input, out, maxSize); Result(mime, name) }
        "image/heic", "image/heif", "image/avif" -> reencode(input, out, mime, name, maxSize)
        "video/mp4", "video/quicktime", "video/3gpp", "video/3gpp2", "video/x-m4v" -> { mp4(input, out); Result(mime, name) }
        else -> { input.copyTo(out, BUF); Result(mime, name) }
    }

    // ---------------------------------------------------------------- JPEG

    private fun jpeg(input: InputStream, out: OutputStream) {
        val inp = DataInputStream(input.buffered(BUF))
        val soi = inp.readUnsignedShort()
        out.write(soi shr 8); out.write(soi and 0xFF)
        if (soi != 0xFFD8) { inp.copyTo(out, BUF); return }
        var orientationWritten = false
        while (true) {
            val b = inp.read()
            if (b < 0) return
            if (b != 0xFF) { out.write(b); inp.copyTo(out, BUF); return } // non interpretabile: copia
            var marker = inp.read()
            while (marker == 0xFF) marker = inp.read() // byte di riempimento
            if (marker < 0) return
            // Senza lunghezza: SOI/EOI/RST/TEM.
            if (marker == 0xD8 || marker == 0xD9 || marker in 0xD0..0xD7 || marker == 0x01) {
                out.write(0xFF); out.write(marker)
                if (marker == 0xD9) { inp.copyTo(out, BUF); return }
                continue
            }
            val len = inp.readUnsignedShort()
            if (len < 2) { out.write(0xFF); out.write(marker); out.write(len shr 8); out.write(len and 0xFF); inp.copyTo(out, BUF); return }
            val data = ByteArray(len - 2)
            inp.readFully(data)
            val drop = marker == 0xE1 || marker in 0xE3..0xED || marker == 0xEF || marker == 0xFE
            if (marker == 0xE1 && !orientationWritten) {
                // Al posto dell'EXIF completo, un EXIF minimo con il solo orientamento.
                exifOrientation(data)?.takeIf { it in 2..8 }?.let { out.write(minimalExif(it)); orientationWritten = true }
            }
            if (!drop) {
                out.write(0xFF); out.write(marker); out.write(len shr 8); out.write(len and 0xFF)
                out.write(data)
            }
            if (marker == 0xDA) { inp.copyTo(out, BUF); return } // inizio dei dati dell'immagine
        }
    }

    /** Orientamento (tag 0x0112) dall'EXIF di un JPEG, se c'è. */
    private fun exifOrientation(d: ByteArray): Int? = runCatching {
        if (d.size < 14 || String(d, 0, 4, Charsets.ISO_8859_1) != "Exif") return null
        val t = 6
        val le = d[t] == 'I'.code.toByte()
        fun u16(p: Int) = if (le) (d[p].toInt() and 0xFF) or ((d[p + 1].toInt() and 0xFF) shl 8)
        else ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)
        fun u32(p: Int) = if (le) (u16(p).toLong() or (u16(p + 2).toLong() shl 16)) else ((u16(p).toLong() shl 16) or u16(p + 2).toLong())
        val ifd = t + u32(t + 4).toInt()
        val count = u16(ifd)
        for (i in 0 until count) {
            val e = ifd + 2 + i * 12
            if (u16(e) == 0x0112) return u16(e + 8)
        }
        null
    }.getOrNull()

    private fun minimalExif(orientation: Int): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xE1.toByte(), 0x00, 0x22,
        'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0,
        'M'.code.toByte(), 'M'.code.toByte(), 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08,
        0x00, 0x01,
        0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, 0x00, orientation.toByte(), 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00,
    )

    // ---------------------------------------------------------------- PNG

    private val PNG_DROP = setOf("eXIf", "tEXt", "zTXt", "iTXt", "tIME")

    private fun png(input: InputStream, out: OutputStream) {
        val inp = DataInputStream(input.buffered(BUF))
        val sig = ByteArray(8)
        inp.readFully(sig)
        out.write(sig)
        val buf = ByteArray(BUF)
        while (true) {
            val len = try { inp.readInt() } catch (_: EOFException) { return }
            val type = ByteArray(4).also { inp.readFully(it) }
            val name = String(type, Charsets.ISO_8859_1)
            if (len < 0) { out.writeInt(len); out.write(type); inp.copyTo(out, BUF); return }
            val keep = name !in PNG_DROP
            if (keep) { out.writeInt(len); out.write(type) }
            var left = len.toLong() + 4 // dati + CRC
            while (left > 0) {
                val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) return
                if (keep) out.write(buf, 0, n)
                left -= n
            }
            if (name == "IEND") { inp.copyTo(out, BUF); return }
        }
    }

    // ---------------------------------------------------------------- WebP

    private fun webp(input: InputStream, out: OutputStream, maxSize: Long) {
        val bytes = readAll(input, maxSize)
        val result = runCatching { stripWebp(bytes) }.getOrNull() ?: bytes
        out.write(result)
    }

    private fun stripWebp(b: ByteArray): ByteArray? {
        if (b.size < 12 || String(b, 0, 4, Charsets.ISO_8859_1) != "RIFF" || String(b, 8, 4, Charsets.ISO_8859_1) != "WEBP") return null
        val chunks = java.io.ByteArrayOutputStream(b.size)
        var p = 12
        while (p + 8 <= b.size) {
            val name = String(b, p, 4, Charsets.ISO_8859_1)
            val size = le32(b, p + 4)
            if (size < 0 || p + 8 + size > b.size) return null
            val padded = size + (size and 1)
            if (name != "EXIF" && name != "XMP ") {
                val chunk = b.copyOfRange(p, minOf(b.size, p + 8 + padded))
                // Il blocco VP8X dichiara se ci sono EXIF/XMP: le indicazioni vengono tolte.
                if (name == "VP8X" && chunk.size > 8) chunk[8] = (chunk[8].toInt() and 0x08.inv() and 0x04.inv()).toByte()
                chunks.write(chunk)
            }
            p += 8 + padded
        }
        val body = chunks.toByteArray()
        val header = "RIFF".toByteArray(Charsets.ISO_8859_1) + le32bytes(body.size + 4) + "WEBP".toByteArray(Charsets.ISO_8859_1)
        return header + body
    }

    // ---------------------------------------------------------------- HEIC / HEIF / AVIF

    private fun reencode(input: InputStream, out: OutputStream, mime: String, name: String, maxSize: Long): Result {
        val bytes = readAll(input, maxSize)
        // ImageDecoder applica già l'orientamento: il JPEG risultante non ha bisogno di EXIF.
        val bmp = runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, _, _ -> d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE }
        }.getOrNull()
        if (bmp == null) {
            // Non decodificabile: inviata com'è (meglio che non poterla inviare).
            out.write(bytes)
            return Result(mime, name)
        }
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
        bmp.recycle()
        return Result("image/jpeg", name.substringBeforeLast('.', name) + ".jpg")
    }

    // ---------------------------------------------------------------- Video (MP4 / MOV / 3GP)

    /** Box \"moov\" più grandi di così si copiano senza modifiche (non succede con i video normali). */
    private const val MAX_MOOV = 64 * 1024 * 1024

    private fun mp4(input: InputStream, out: OutputStream) {
        val inp = DataInputStream(input.buffered(BUF))
        val buf = ByteArray(BUF)
        while (true) {
            val header = ByteArray(8)
            val first = inp.read()
            if (first < 0) return
            header[0] = first.toByte()
            inp.readFully(header, 1, 7)
            var size = be32(header, 0).toLong() and 0xFFFFFFFFL
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            var headerLen = 8
            var large: ByteArray? = null
            if (size == 1L) {
                large = ByteArray(8).also { inp.readFully(it) }
                size = ByteBuffer.wrap(large).long
                headerLen = 16
            }
            if (size == 0L) { out.write(header); large?.let(out::write); inp.copyTo(out, BUF); return } // fino alla fine
            if (size < headerLen) { out.write(header); large?.let(out::write); inp.copyTo(out, BUF); return }
            val payload = size - headerLen
            if (type == "moov" && payload <= MAX_MOOV) {
                val data = ByteArray(payload.toInt())
                inp.readFully(data)
                runCatching { cleanBoxes(data, 0, data.size) }
                out.write(header); large?.let(out::write); out.write(data)
            } else {
                out.write(header); large?.let(out::write)
                var left = payload
                while (left > 0) {
                    val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) return
                    out.write(buf, 0, n)
                    left -= n
                }
            }
        }
    }

    /** Scende in moov → trak; dentro udta/meta cancella la posizione. */
    private fun cleanBoxes(d: ByteArray, start: Int, end: Int) {
        var p = start
        while (p + 8 <= end) {
            var size = be32(d, p).toLong() and 0xFFFFFFFFL
            var hdr = 8
            if (size == 1L && p + 16 <= end) { size = ByteBuffer.wrap(d, p + 8, 8).long; hdr = 16 }
            if (size == 0L) size = (end - p).toLong()
            if (size < hdr || p + size > end) return
            val type = String(d, p + 4, 4, Charsets.ISO_8859_1)
            val boxEnd = (p + size).toInt()
            when (type) {
                "trak" -> cleanBoxes(d, p + hdr, boxEnd)
                "udta", "meta" -> scrubLocation(d, p + hdr, boxEnd)
            }
            p = boxEnd
        }
    }

    private val ISO6709 = Regex("[+-]\\d{2}(\\.\\d+)?[+-]\\d{3}(\\.\\d+)?([+-]\\d+(\\.\\d+)?)?/?")

    private fun scrubLocation(d: ByteArray, start: Int, end: Int) {
        // ©xyz (posizione dei video Android/QuickTime): diventa un box \"free\" azzerato.
        for (i in start + 4 until end - 4) {
            if ((d[i].toInt() and 0xFF) == 0xA9 && d[i + 1] == 'x'.code.toByte() && d[i + 2] == 'y'.code.toByte() && d[i + 3] == 'z'.code.toByte()) {
                val size = be32(d, i - 4)
                if (size in 8..(end - (i - 4))) {
                    "free".toByteArray(Charsets.ISO_8859_1).copyInto(d, i)
                    java.util.Arrays.fill(d, i + 4, i - 4 + size, 0)
                }
            }
        }
        // Coordinate in formato ISO 6709 (es. \"+45.4642+009.1900/\", usato anche da Apple): cifre azzerate.
        val text = String(d, start, end - start, Charsets.ISO_8859_1)
        ISO6709.findAll(text).forEach { m ->
            for (k in m.range) {
                val idx = start + k
                if (d[idx] in '1'.code.toByte()..'9'.code.toByte()) d[idx] = '0'.code.toByte()
            }
        }
    }

    // ---------------------------------------------------------------- Utilità

    private const val BUF = 64 * 1024

    private fun readAll(input: InputStream, maxSize: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(BUF)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxSize) throw java.io.IOException("File troppo grande")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun be32(b: ByteArray, p: Int) =
        ((b[p].toInt() and 0xFF) shl 24) or ((b[p + 1].toInt() and 0xFF) shl 16) or ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)

    private fun le32(b: ByteArray, p: Int) =
        (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or ((b[p + 2].toInt() and 0xFF) shl 16) or ((b[p + 3].toInt() and 0xFF) shl 24)

    private fun le32bytes(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    private fun OutputStream.writeInt(v: Int) {
        write(v ushr 24); write(v ushr 16 and 0xFF); write(v ushr 8 and 0xFF); write(v and 0xFF)
    }
}
