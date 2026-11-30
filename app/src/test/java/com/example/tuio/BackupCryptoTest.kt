package com.example.tuio

import com.example.tuio.crypto.BackupCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.random.Random

class BackupCryptoTest {

    // Few iterations only to speed up the tests (minimum accepted when reading: 100,000).
    private val iterations = 100_000

    private fun encrypt(data: ByteArray, password: String): ByteArray {
        val out = ByteArrayOutputStream()
        BackupCrypto.encrypt(out, password.toCharArray(), iterations).use { it.write(data) }
        return out.toByteArray()
    }

    private fun decrypt(file: ByteArray, password: String): ByteArray =
        BackupCrypto.decrypt(ByteArrayInputStream(file), password.toCharArray()).use { it.readBytes() }

    @Test
    fun `cifra e decifra dati di varie dimensioni`() {
        for (size in listOf(0, 1, 65_536, 65_537, 300_000)) {
            val data = Random(size).nextBytes(size)
            assertArrayEquals("size=$size", data, decrypt(encrypt(data, "Password-Lunga-2026!"), "Password-Lunga-2026!"))
        }
    }

    @Test
    fun `password sbagliata viene rifiutata`() {
        val file = encrypt(ByteArray(1000), "Password-Giusta-123!")
        try {
            decrypt(file, "Password-Sbagliata-123!")
            fail("Doveva fallire")
        } catch (e: BackupCrypto.WrongPasswordException) {
            // atteso
        }
    }

    @Test
    fun `file troncato viene rifiutato`() {
        val file = encrypt(Random(1).nextBytes(200_000), "Password-Lunga-2026!")
        try {
            decrypt(file.copyOf(file.size - 30_000), "Password-Lunga-2026!")
            fail("Doveva fallire")
        } catch (e: IOException) {
            // expected: truncated or non-authentic block
        }
    }

    @Test
    fun `byte modificato viene rifiutato`() {
        val file = encrypt(Random(2).nextBytes(10_000), "Password-Lunga-2026!")
        file[file.size / 2] = (file[file.size / 2].toInt() xor 1).toByte()
        try {
            decrypt(file, "Password-Lunga-2026!")
            fail("Doveva fallire")
        } catch (e: IOException) {
            // atteso
        }
    }

    @Test
    fun `valutazione robustezza password`() {
        assertEquals(0, BackupCrypto.strength("corta"))
        assertTrue(BackupCrypto.strength("Gatto-Rosso-Mangia-42-Mele!") >= 3)
    }
}
