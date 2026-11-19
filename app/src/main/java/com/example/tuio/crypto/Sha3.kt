package com.example.tuio.crypto

/**
 * SHA3-256 (FIPS 202). Serve solo per il checksum degli indirizzi .onion v3, perché Android
 * non garantisce SHA3 in MessageDigest su tutte le versioni supportate (minSdk 28).
 * Verificato contro l'implementazione della JVM nei test unitari.
 */
object Sha3 {

    private const val RATE = 136 // (1600 - 2*256) / 8

    private val RC = listOf(
        "0000000000000001", "0000000000008082", "800000000000808A", "8000000080008000",
        "000000000000808B", "0000000080000001", "8000000080008081", "8000000000008009",
        "000000000000008A", "0000000000000088", "0000000080008009", "000000008000000A",
        "000000008000808B", "800000000000008B", "8000000000008089", "8000000000008003",
        "8000000000008002", "8000000000000080", "000000000000800A", "800000008000000A",
        "8000000080008081", "8000000000008080", "0000000080000001", "8000000080008008",
    ).map { it.toULong(16).toLong() }

    private val ROTC = intArrayOf(1, 3, 6, 10, 15, 21, 28, 36, 45, 55, 2, 14, 27, 41, 56, 8, 25, 43, 62, 18, 39, 61, 20, 44)
    private val PILN = intArrayOf(10, 7, 11, 17, 18, 3, 5, 16, 8, 21, 24, 4, 15, 23, 19, 13, 12, 2, 20, 14, 22, 9, 6, 1)

    fun sha256(input: ByteArray): ByteArray {
        val padded = (input.size / RATE + 1) * RATE
        val buf = ByteArray(padded)
        input.copyInto(buf)
        buf[input.size] = (buf[input.size].toInt() or 0x06).toByte()
        buf[padded - 1] = (buf[padded - 1].toInt() or 0x80).toByte()

        val state = LongArray(25)
        for (offset in 0 until padded step RATE) {
            for (i in 0 until RATE / 8) state[i] = state[i] xor readLongLE(buf, offset + i * 8)
            keccakF(state)
        }
        val out = ByteArray(32)
        for (i in 0 until 4) for (b in 0 until 8) out[i * 8 + b] = (state[i] ushr (8 * b)).toByte()
        return out
    }

    private fun readLongLE(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    private fun keccakF(s: LongArray) {
        val bc = LongArray(5)
        for (round in 0 until 24) {
            // θ
            for (i in 0 until 5) bc[i] = s[i] xor s[i + 5] xor s[i + 10] xor s[i + 15] xor s[i + 20]
            for (i in 0 until 5) {
                val t = bc[(i + 4) % 5] xor bc[(i + 1) % 5].rotateLeft(1)
                for (j in 0 until 25 step 5) s[j + i] = s[j + i] xor t
            }
            // ρ e π
            var t = s[1]
            for (i in 0 until 24) {
                val j = PILN[i]
                val tmp = s[j]
                s[j] = t.rotateLeft(ROTC[i])
                t = tmp
            }
            // χ
            for (j in 0 until 25 step 5) {
                for (i in 0 until 5) bc[i] = s[j + i]
                for (i in 0 until 5) s[j + i] = s[j + i] xor (bc[(i + 1) % 5].inv() and bc[(i + 2) % 5])
            }
            // ι
            s[0] = s[0] xor RC[round]
        }
    }
}
