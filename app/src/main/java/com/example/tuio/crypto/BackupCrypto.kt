package com.example.tuio.crypto

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cifratura dei backup protetti da password.
 *
 * Formato file:
 * ```
 * "TUIOBAK1" | versione(1) | iterazioni PBKDF2 (4) | sale (16) | prefisso nonce (8)
 * poi blocchi:  ultimo(1) | lunghezza(4) | AES-256-GCM(blocco ≤ 64 KB)
 * ```
 * - Chiave = PBKDF2-HMAC-SHA256(password, sale, 600.000 iterazioni): rende lentissimo provare
 *   password a caso.
 * - Nonce = prefisso casuale + contatore del blocco: i blocchi non si possono riordinare.
 * - Dato associato = intestazione + flag "ultimo blocco": un file troncato o manomesso viene
 *   rifiutato, e una password sbagliata si scopre al primo blocco.
 */
object BackupCrypto {

    // Firma del formato: resta "TUIOBAK1" anche dopo il cambio di nome in Kumo, così i backup
    // già creati restano leggibili. Non va mai cambiata.
    private val MAGIC = "TUIOBAK1".toByteArray()
    private const val VERSION: Byte = 1
    const val ITERATIONS = 600_000
    private const val SALT_LEN = 16
    private const val PREFIX_LEN = 8
    private const val CHUNK = 64 * 1024
    private const val TAG_BITS = 128
    private val random = SecureRandom()

    // I messaggi sono solo per i log: l'interfaccia mostra un testo tradotto in base al tipo.
    class WrongPasswordException : IOException("Wrong password or damaged backup")

    /** File che non è un backup Kumo, di versione non supportata, danneggiato o troncato. */
    class InvalidBackupException(message: String) : IOException(message)

    fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** Stream che cifra tutto ciò che vi si scrive. Va SEMPRE chiuso (scrive il blocco finale). */
    fun encrypt(out: OutputStream, password: CharArray, iterations: Int = ITERATIONS): OutputStream {
        val salt = ByteArray(SALT_LEN).also(random::nextBytes)
        val prefix = ByteArray(PREFIX_LEN).also(random::nextBytes)
        val header = ByteBuffer.allocate(MAGIC.size + 1 + 4 + SALT_LEN + PREFIX_LEN)
            .put(MAGIC).put(VERSION).putInt(iterations).put(salt).put(prefix).array()
        out.write(header)
        return EncryptingStream(DataOutputStream(out), deriveKey(password, salt, iterations), header, prefix)
    }

    /** Stream che decifra un backup; lancia [WrongPasswordException] se la password è sbagliata. */
    fun decrypt(input: InputStream, password: CharArray): InputStream {
        val data = DataInputStream(input)
        val magic = ByteArray(MAGIC.size).also { data.readFully(it) }
        if (!magic.contentEquals(MAGIC)) throw InvalidBackupException("Not a Kumo backup")
        val version = data.readByte()
        if (version != VERSION) throw InvalidBackupException("Unsupported backup version")
        val iterations = data.readInt()
        if (iterations !in 100_000..10_000_000) throw InvalidBackupException("Invalid backup")
        val salt = ByteArray(SALT_LEN).also { data.readFully(it) }
        val prefix = ByteArray(PREFIX_LEN).also { data.readFully(it) }
        val header = ByteBuffer.allocate(MAGIC.size + 1 + 4 + SALT_LEN + PREFIX_LEN)
            .put(MAGIC).put(version).putInt(iterations).put(salt).put(prefix).array()
        return DecryptingStream(data, deriveKey(password, salt, iterations), header, prefix)
    }

    private fun cipher(mode: Int, key: ByteArray, prefix: ByteArray, counter: Int, header: ByteArray, last: Boolean): Cipher {
        val nonce = ByteBuffer.allocate(12).put(prefix).putInt(counter).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(header)
            updateAAD(byteArrayOf(if (last) 1 else 0))
        }
    }

    private class EncryptingStream(
        private val out: DataOutputStream,
        private val key: ByteArray,
        private val header: ByteArray,
        private val prefix: ByteArray,
    ) : OutputStream() {
        private val buf = ByteArray(CHUNK)
        private var len = 0
        private var counter = 0
        private var closed = false

        override fun write(b: Int) {
            if (len == CHUNK) emit(last = false)
            buf[len++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, n: Int) {
            var o = off
            var remaining = n
            while (remaining > 0) {
                if (len == CHUNK) emit(last = false)
                val take = minOf(remaining, CHUNK - len)
                System.arraycopy(b, o, buf, len, take)
                len += take
                o += take
                remaining -= take
            }
        }

        private fun emit(last: Boolean) {
            val ct = cipher(Cipher.ENCRYPT_MODE, key, prefix, counter++, header, last).doFinal(buf, 0, len)
            out.writeByte(if (last) 1 else 0)
            out.writeInt(ct.size)
            out.write(ct)
            len = 0
        }

        override fun flush() = out.flush()

        override fun close() {
            if (closed) return
            closed = true
            emit(last = true)
            out.flush()
            out.close()
            key.fill(0)
        }
    }

    private class DecryptingStream(
        private val input: DataInputStream,
        private val key: ByteArray,
        private val header: ByteArray,
        private val prefix: ByteArray,
    ) : InputStream() {
        private var buf = ByteArray(0)
        private var pos = 0
        private var counter = 0
        private var finished = false

        private fun fill(): Boolean {
            while (pos >= buf.size) {
                if (finished) return false
                val flag = try {
                    input.readUnsignedByte()
                } catch (_: EOFException) {
                    throw InvalidBackupException("Truncated backup")
                }
                val n = input.readInt()
                if (n < 16 || n > CHUNK + 16) throw InvalidBackupException("Damaged backup")
                val ct = ByteArray(n).also { input.readFully(it) }
                val last = flag == 1
                buf = try {
                    cipher(Cipher.DECRYPT_MODE, key, prefix, counter++, header, last).doFinal(ct)
                } catch (_: AEADBadTagException) {
                    throw WrongPasswordException()
                }
                pos = 0
                if (last) finished = true
            }
            return true
        }

        override fun read(): Int = if (!fill()) -1 else buf[pos++].toInt() and 0xFF

        override fun read(b: ByteArray, off: Int, n: Int): Int {
            if (n == 0) return 0
            if (!fill()) return -1
            val take = minOf(n, buf.size - pos)
            System.arraycopy(buf, pos, b, off, take)
            pos += take
            return take
        }

        override fun close() {
            input.close()
            key.fill(0)
        }
    }

    /** Valutazione semplice della robustezza della password (0 = inaccettabile … 4 = ottima). */
    fun strength(password: String): Int {
        if (password.length < 12) return 0
        val classes = listOf(
            password.any { it.isLowerCase() },
            password.any { it.isUpperCase() },
            password.any { it.isDigit() },
            password.any { !it.isLetterOrDigit() },
        ).count { it }
        return when {
            password.length >= 20 && classes >= 3 -> 4
            password.length >= 16 && classes >= 3 -> 3
            classes >= 3 || password.length >= 20 -> 2
            else -> 1
        }
    }
}
