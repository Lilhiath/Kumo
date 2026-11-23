package com.example.tuio

import com.example.tuio.data.MediaMetadata
import com.example.tuio.data.Polls
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class MediaMetadataTest {

    private fun strip(mime: String, input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        MediaMetadata.copyStripped(mime, "x", input.inputStream(), out, 10_000_000)
        return out.toByteArray()
    }

    private fun ByteArray.contains(s: String) = String(this, Charsets.ISO_8859_1).contains(s)

    private fun seg(marker: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }

    /** EXIF big-endian con orientamento 6 e un finto blocco GPS. */
    private fun exif(): ByteArray {
        val tiff = byteArrayOf(
            'M'.code.toByte(), 'M'.code.toByte(), 0, 0x2A, 0, 0, 0, 8,
            0, 1,
            0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0,
            0, 0, 0, 0,
        )
        return "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff + "GPSLatitude45.4642SamsungSM-G991B".toByteArray()
    }

    @Test
    fun `jpeg perde EXIF XMP e commenti ma tiene orientamento e immagine`() {
        val image = byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 4, 1, 2) + ByteArray(50) { 7 } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) +
            seg(0xE0, "JFIF\u0000xx".toByteArray(Charsets.ISO_8859_1)) +
            seg(0xE1, exif()) +
            seg(0xE1, "http://ns.adobe.com/xap/1.0/ <x:xmpmeta>Pixel 8</x:xmpmeta>".toByteArray()) +
            seg(0xFE, "commento segreto".toByteArray()) +
            seg(0xDB, ByteArray(10) { 3 }) + image
        val out = strip("image/jpeg", jpeg)
        assertFalse(out.contains("GPSLatitude"))
        assertFalse(out.contains("SM-G991B"))
        assertFalse(out.contains("xmpmeta"))
        assertFalse(out.contains("commento"))
        assertTrue(out.contains("JFIF"))
        assertTrue(out.contains("Exif")) // EXIF minimo, solo con l'orientamento
        // I dati dell'immagine restano identici, in fondo al file.
        assertArrayEquals(image, out.copyOfRange(out.size - image.size, out.size))
    }

    @Test
    fun `png perde i blocchi di testo`() {
        fun chunk(type: String, data: ByteArray): ByteArray {
            val len = data.size
            return byteArrayOf((len shr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()) +
                type.toByteArray(Charsets.ISO_8859_1) + data + ByteArray(4)
        }
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) +
            chunk("IHDR", ByteArray(13)) +
            chunk("tEXt", "Location\u000045.4642,9.19".toByteArray(Charsets.ISO_8859_1)) +
            chunk("eXIf", exif()) +
            chunk("IDAT", ByteArray(20) { 9 }) +
            chunk("IEND", ByteArray(0))
        val out = strip("image/png", png)
        assertFalse(out.contains("Location"))
        assertFalse(out.contains("GPSLatitude"))
        assertTrue(out.contains("IHDR"))
        assertTrue(out.contains("IDAT"))
        assertTrue(out.contains("IEND"))
    }

    @Test
    fun `video perde la posizione`() {
        fun box(type: String, payload: ByteArray): ByteArray {
            val size = payload.size + 8
            return byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(), (size shr 8).toByte(), size.toByte()) +
                type.toByteArray(Charsets.ISO_8859_1) + payload
        }
        val xyz = box("©xyz", byteArrayOf(0, 18, 0x15, 0xC7.toByte()) + "+45.4642+009.1900/".toByteArray())
        val appleMeta = box("meta", "com.apple.quicktime.location.ISO6709 +45.4642+009.1900+120.000/".toByteArray())
        val moov = box("moov", box("mvhd", ByteArray(20)) + box("udta", xyz) + appleMeta)
        val mdat = box("mdat", ByteArray(100) { 5 })
        val mp4 = box("ftyp", "isom".toByteArray()) + moov + mdat
        val out = strip("video/mp4", mp4)
        assertEquals(mp4.size, out.size) // stesse dimensioni: nessun box spostato
        assertFalse(out.contains("45.4642"))
        assertFalse(out.contains("009.19"))
        assertTrue(out.contains("mdat"))
        assertArrayEquals(mdat, out.copyOfRange(out.size - mdat.size, out.size))
    }

    @Test
    fun `altri file restano identici`() {
        val pdf = "%PDF-1.7 qualcosa".toByteArray()
        assertArrayEquals(pdf, strip("application/pdf", pdf))
    }

    @Test
    fun `sondaggio si codifica e si rilegge`() {
        val body = Polls.encode("Dove ci vediamo?", listOf("Bar", "Parco", "", "Bar", "Casa\nmia"), multi = true)
        assertNotNull(body)
        val poll = Polls.parse(body!!)!!
        assertEquals("Dove ci vediamo?", poll.question)
        assertEquals(listOf("Bar", "Parco", "Casa mia"), poll.options)
        assertTrue(poll.multi)
        assertEquals(listOf(0, 2), Polls.validChoices(poll, listOf(2, 0, 9, -1, 0)))
        assertTrue(Polls.plain(body).startsWith("Dove ci vediamo?\n• Bar"))
        // Un normale messaggio non è un sondaggio; una sola opzione non basta.
        assertNull(Polls.parse("📊 Dove?\n• Bar\n• Parco"))
        assertNull(Polls.encode("Domanda", listOf("solo una"), multi = false))
        val single = Polls.parse(Polls.encode("Sì o no?", listOf("Sì", "No"), multi = false)!!)!!
        assertEquals(listOf(1), Polls.validChoices(single, listOf(1, 0)))
    }
}
