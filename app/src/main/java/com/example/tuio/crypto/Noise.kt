package com.example.tuio.crypto

import com.google.crypto.tink.subtle.X25519
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Noise_IK_25519_ChaChaPoly_SHA256 (https://noiseprotocol.org/noise.html).
 *
 *   <- s
 *   ...
 *   -> e, es, s, ss
 *   <- e, ee, se
 *
 * - Chi si collega conosce già la chiave statica dell'altro (dall'invito o dal contatto).
 * - Entrambi si autenticano con la propria chiave statica: nessun intermediario può
 *   impersonare un contatto.
 * - Le chiavi effimere danno forward secrecy: rubare le chiavi in futuro non permette di
 *   decifrare connessioni passate.
 */
object Noise {

    private const val PROTOCOL = "Noise_IK_25519_ChaChaPoly_SHA256" // esattamente 32 byte
    private val PROLOGUE = "TuIo/1".toByteArray()
    private const val DH_LEN = 32
    private const val TAG_LEN = 16
    const val MAX_MESSAGE = 65535

    class Result(val channel: SecureChannel, val remoteStatic: ByteArray, val remotePayload: ByteArray)

    /** Lato che apre la connessione. */
    fun initiate(socket: Socket, local: KeyPair, remoteStatic: ByteArray, payload: ByteArray): Result {
        val io = FrameIO(socket)
        val ss = SymmetricState().apply { mixHash(PROLOGUE); mixHash(remoteStatic) }

        // -> e, es, s, ss
        val ePriv = X25519.generatePrivateKey()
        val ePub = X25519.publicFromPrivate(ePriv)
        ss.mixHash(ePub)
        ss.mixKey(X25519.computeSharedSecret(ePriv, remoteStatic))
        val encS = ss.encryptAndHash(local.publicKey)
        ss.mixKey(X25519.computeSharedSecret(local.privateKey, remoteStatic))
        val encP = ss.encryptAndHash(payload)
        io.write(ePub + encS + encP)

        // <- e, ee, se
        val msg2 = io.read()
        if (msg2.size < DH_LEN + TAG_LEN) throw IOException("Risposta handshake troppo corta")
        val re = msg2.copyOfRange(0, DH_LEN)
        ss.mixHash(re)
        ss.mixKey(X25519.computeSharedSecret(ePriv, re))
        ss.mixKey(X25519.computeSharedSecret(local.privateKey, re))
        val respPayload = ss.decryptAndHash(msg2.copyOfRange(DH_LEN, msg2.size))
        ePriv.fill(0)

        val (c1, c2) = ss.split()
        return Result(SecureChannel(socket, io, send = c1, recv = c2), remoteStatic, respPayload)
    }

    /**
     * Lato che riceve la connessione. [authorize] riceve la chiave statica e il payload del
     * peer e restituisce il payload di risposta, oppure null per rifiutare (connessione chiusa
     * senza rispondere).
     */
    suspend fun respond(
        socket: Socket,
        local: KeyPair,
        authorize: suspend (remoteStatic: ByteArray, payload: ByteArray) -> ByteArray?,
    ): Result? {
        val io = FrameIO(socket)
        val ss = SymmetricState().apply { mixHash(PROLOGUE); mixHash(local.publicKey) }

        // -> e, es, s, ss
        val msg1 = io.read()
        if (msg1.size < DH_LEN + DH_LEN + TAG_LEN + TAG_LEN) throw IOException("Handshake troppo corto")
        val re = msg1.copyOfRange(0, DH_LEN)
        ss.mixHash(re)
        ss.mixKey(X25519.computeSharedSecret(local.privateKey, re))
        val rs = ss.decryptAndHash(msg1.copyOfRange(DH_LEN, DH_LEN + DH_LEN + TAG_LEN))
        ss.mixKey(X25519.computeSharedSecret(local.privateKey, rs))
        val payload = ss.decryptAndHash(msg1.copyOfRange(DH_LEN + DH_LEN + TAG_LEN, msg1.size))

        val response = authorize(rs, payload) ?: return null

        // <- e, ee, se
        val ePriv = X25519.generatePrivateKey()
        val ePub = X25519.publicFromPrivate(ePriv)
        ss.mixHash(ePub)
        ss.mixKey(X25519.computeSharedSecret(ePriv, re))
        ss.mixKey(X25519.computeSharedSecret(ePriv, rs))
        val encP = ss.encryptAndHash(response)
        io.write(ePub + encP)
        ePriv.fill(0)

        val (c1, c2) = ss.split()
        return Result(SecureChannel(socket, io, send = c2, recv = c1), rs, payload)
    }

    // ------------------------------------------------------------------ Primitive Noise

    class CipherState(private val key: ByteArray?) {
        private var nonce = 0L

        fun encrypt(ad: ByteArray, plaintext: ByteArray): ByteArray {
            val k = key ?: return plaintext
            return cipher(Cipher.ENCRYPT_MODE, k, nonce++, ad).doFinal(plaintext)
        }

        fun decrypt(ad: ByteArray, ciphertext: ByteArray): ByteArray {
            val k = key ?: return ciphertext
            return try {
                cipher(Cipher.DECRYPT_MODE, k, nonce++, ad).doFinal(ciphertext)
            } catch (e: AEADBadTagException) {
                throw IOException("Messaggio manomesso o chiave errata", e)
            }
        }

        private fun cipher(mode: Int, k: ByteArray, n: Long, ad: ByteArray): Cipher {
            if (n == -1L) throw IOException("Nonce esaurito")
            val iv = ByteArray(12)
            for (i in 0 until 8) iv[4 + i] = (n ushr (8 * i)).toByte() // little-endian
            // Android (Conscrypt) usa il primo nome, la JVM desktop (test) il secondo.
            val c = runCatching { Cipher.getInstance("ChaCha20/Poly1305/NoPadding") }
                .getOrElse { Cipher.getInstance("ChaCha20-Poly1305") }
            return c.apply {
                init(mode, SecretKeySpec(k, "ChaCha20"), IvParameterSpec(iv))
                updateAAD(ad)
            }
        }
    }

    private class SymmetricState {
        var h: ByteArray = PROTOCOL.toByteArray().also { check(it.size == 32) }
        var ck: ByteArray = h.copyOf()
        var cipher = CipherState(null)

        fun mixHash(data: ByteArray) {
            h = sha256(h + data)
        }

        fun mixKey(ikm: ByteArray) {
            val (newCk, tempK) = hkdf2(ck, ikm)
            ck = newCk
            cipher = CipherState(tempK)
            ikm.fill(0)
        }

        fun encryptAndHash(pt: ByteArray): ByteArray = cipher.encrypt(h, pt).also { mixHash(it) }
        fun decryptAndHash(ct: ByteArray): ByteArray = cipher.decrypt(h, ct).also { mixHash(ct) }

        fun split(): Pair<CipherState, CipherState> {
            val (k1, k2) = hkdf2(ck, ByteArray(0))
            return CipherState(k1) to CipherState(k2)
        }
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    private fun hkdf2(ck: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
        val temp = hmac(ck, ikm)
        val o1 = hmac(temp, byteArrayOf(1))
        val o2 = hmac(temp, o1 + byteArrayOf(2))
        return o1 to o2
    }
}

/** Messaggi con prefisso di lunghezza (2 byte, big-endian) su un socket. */
class FrameIO(socket: Socket) {
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = DataOutputStream(socket.getOutputStream().buffered())

    fun write(data: ByteArray) {
        if (data.size > Noise.MAX_MESSAGE) throw IOException("Frame troppo grande")
        output.writeShort(data.size)
        output.write(data)
        output.flush()
    }

    fun read(): ByteArray {
        val len = input.readUnsignedShort()
        return ByteArray(len).also { input.readFully(it) }
    }
}

/** Canale cifrato e autenticato dopo l'handshake. Thread-safe in scrittura. */
class SecureChannel internal constructor(
    private val socket: Socket,
    private val io: FrameIO,
    private val send: Noise.CipherState,
    private val recv: Noise.CipherState,
) {
    private val writeLock = Any()
    private val empty = ByteArray(0)

    /** Massimo testo in chiaro per frame. */
    val maxPlaintext = Noise.MAX_MESSAGE - 16

    fun send(plaintext: ByteArray) = synchronized(writeLock) {
        io.write(send.encrypt(empty, plaintext))
    }

    fun receive(): ByteArray = recv.decrypt(empty, io.read())

    fun close() = runCatching { socket.close() }
}
