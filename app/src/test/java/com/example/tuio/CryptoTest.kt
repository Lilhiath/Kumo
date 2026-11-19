package com.example.tuio

import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Onion
import com.example.tuio.crypto.Sha3
import com.google.crypto.tink.subtle.X25519
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import kotlin.random.Random

class CryptoTest {

    @Test
    fun `sha3-256 coincide con la JVM su lunghezze diverse`() {
        val jvm = MessageDigest.getInstance("SHA3-256")
        for (len in listOf(0, 1, 55, 135, 136, 137, 271, 272, 1000)) {
            val data = Random(len).nextBytes(len)
            assertArrayEquals("len=$len", jvm.digest(data), Sha3.sha256(data))
        }
    }

    @Test
    fun `vettore noto sha3-256 della stringa vuota`() {
        val hex = Sha3.sha256(ByteArray(0)).joinToString("") { "%02x".format(it) }
        assertEquals("a7ffc6f8bf1ed76651c14756a061d662f580ff4de43b49fa82d80a4b80f8434a", hex)
    }

    @Test
    fun `indirizzo onion v3 ha il formato corretto`() {
        val address = Onion.address(Random.nextBytes(32))
        assertEquals(62, address.length)
        assertTrue(address.endsWith("d.onion")) // versione 3 → ultimo carattere base32 'd'
        assertTrue(address.removeSuffix(".onion").all { it in 'a'..'z' || it in '2'..'7' })
    }

    @Test
    fun `chiave tor espansa e clampata`() {
        val blob = Onion.torKeyBlob(Random.nextBytes(32))
        val raw = java.util.Base64.getDecoder().decode(blob.removePrefix("ED25519-V3:"))
        assertEquals(64, raw.size)
        assertEquals(0, raw[0].toInt() and 7)
        assertEquals(64, raw[31].toInt() and 0xC0)
    }

    @Suppress("unused")
    private fun keyPair(): KeyPair {
        val priv = X25519.generatePrivateKey()
        return KeyPair(X25519.publicFromPrivate(priv), priv)
    }
}
