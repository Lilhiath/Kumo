package com.example.tuio.crypto

import java.security.MessageDigest
import java.util.Base64

/** Utilità per gli onion service Tor v3 (indirizzi .onion derivati da una chiave Ed25519). */
object Onion {

    private const val VERSION: Byte = 3
    private const val BASE32 = "abcdefghijklmnopqrstuvwxyz234567"

    /** Indirizzo `xxxxxxxx….onion` (56 caratteri + suffisso) di una chiave pubblica Ed25519. */
    fun address(publicKey: ByteArray): String {
        require(publicKey.size == 32)
        val checksum = Sha3.sha256(".onion checksum".toByteArray() + publicKey + VERSION).copyOf(2)
        return base32(publicKey + checksum + VERSION) + ".onion"
    }

    /**
     * Chiave privata nel formato richiesto da ADD_ONION ("ED25519-V3:<base64>"):
     * SHA-512 del seed, con i primi 32 byte "clamped" come da RFC 8032.
     */
    fun torKeyBlob(seed: ByteArray): String {
        require(seed.size == 32)
        val h = MessageDigest.getInstance("SHA-512").digest(seed)
        h[0] = (h[0].toInt() and 248).toByte()
        h[31] = (h[31].toInt() and 127).toByte()
        h[31] = (h[31].toInt() or 64).toByte()
        return "ED25519-V3:" + Base64.getEncoder().encodeToString(h).also { h.fill(0) }
    }

    private fun base32(data: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                sb.append(BASE32[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(BASE32[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }
}
