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
 * Noise_IK_25519_ChaChaPoly_SHA256 (https://noiseprotocol.org/noise.html), optionally HYBRID
 * post-quantum: before it, an ephemeral ML-KEM-768 exchange (FIPS 203).
 *
 *   [-> KPQ1 || ek]          post-quantum only: initiator's ephemeral ML-KEM key
 *   [<- ct]                  responder encapsulates a secret to it
 *   <- s
 *   ...
 *   -> e, es, s, ss
 *   <- e, ee, se
 *
 * - The initiator already knows the other side's static key (from the invite or the contact).
 * - Both sides authenticate with their own static key: no intermediary can impersonate a
 *   contact.
 * - Ephemeral keys provide forward secrecy: stealing the keys in the future does not allow
 *   decrypting past connections.
 * - Post-quantum: the ML-KEM secret is mixed into the chaining key BEFORE anything is encrypted,
 *   like a Noise psk0, and ek / ct are bound into the transcript hash. Everything (identities,
 *   handshake payloads, all the traffic) then depends on BOTH X25519 and ML-KEM: someone who
 *   records the traffic today and gets a quantum computer tomorrow still has to break ML-KEM.
 *   Authentication stays X25519 (an attacker would need a quantum computer DURING the
 *   connection, not afterwards).
 * - Compatibility: the responder recognizes the post-quantum opening by its first frame
 *   (magic + exact length; a classic first message starts with a random X25519 key). The
 *   initiator uses it only with contacts whose Kumo is known to support it (see
 *   HandshakePayload.postQuantum), so phones not yet updated keep working.
 */
object Noise {

    private const val PROTOCOL = "Noise_IK_25519_ChaChaPoly_SHA256" // exactly 32 bytes
    private val PROLOGUE = "TuIo/1".toByteArray()
    /** Different prologue: a post-quantum handshake can never be mistaken for a classic one. */
    private val PROLOGUE_PQ = "Kumo/2 ML-KEM-768+X25519".toByteArray()
    private val PQ_MAGIC = "KPQ1".toByteArray()
    private const val DH_LEN = 32
    private const val TAG_LEN = 16
    const val MAX_MESSAGE = 65535

    class Result(
        val channel: SecureChannel,
        val remoteStatic: ByteArray,
        val remotePayload: ByteArray,
        /** The hybrid X25519 + ML-KEM-768 handshake was used. */
        val postQuantum: Boolean,
    )

    /** Side that opens the connection. [postQuantum]: hybrid handshake (the other side must support it). */
    fun initiate(socket: Socket, local: KeyPair, remoteStatic: ByteArray, payload: ByteArray, postQuantum: Boolean = false): Result {
        val io = FrameIO(socket)
        val ss = SymmetricState()
        if (postQuantum) {
            val kem = MlKem.generate()
            io.write(PQ_MAGIC + kem.encapsulationKey)
            val ct = io.read()
            if (ct.size != MlKem.CT_LEN) throw IOException("Risposta post-quantum non valida")
            ss.mixHash(PROLOGUE_PQ)
            ss.mixHash(kem.encapsulationKey)
            ss.mixHash(ct)
            ss.mixKey(kem.decapsulate(ct))
        } else {
            ss.mixHash(PROLOGUE)
        }
        ss.mixHash(remoteStatic)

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
        return Result(SecureChannel(socket, io, send = c1, recv = c2), remoteStatic, respPayload, postQuantum)
    }

    /**
     * Side that receives the connection. [authorize] gets the peer's static key and payload and
     * returns the response payload, or null to refuse (the connection is closed without a
     * reply).
     */
    suspend fun respond(
        socket: Socket,
        local: KeyPair,
        authorize: suspend (remoteStatic: ByteArray, payload: ByteArray) -> ByteArray?,
    ): Result? {
        val io = FrameIO(socket)
        val ss = SymmetricState()
        var msg1 = io.read()
        // Post-quantum opening (magic + exact length) or directly the classic first message.
        val postQuantum = msg1.size == PQ_MAGIC.size + MlKem.EK_LEN &&
            msg1.copyOfRange(0, PQ_MAGIC.size).contentEquals(PQ_MAGIC)
        if (postQuantum) {
            val ek = msg1.copyOfRange(PQ_MAGIC.size, msg1.size)
            val (ct, secret) = MlKem.encapsulate(ek)
            io.write(ct)
            ss.mixHash(PROLOGUE_PQ)
            ss.mixHash(ek)
            ss.mixHash(ct)
            ss.mixKey(secret)
            msg1 = io.read()
        } else {
            ss.mixHash(PROLOGUE)
        }
        ss.mixHash(local.publicKey)

        // -> e, es, s, ss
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
        return Result(SecureChannel(socket, io, send = c2, recv = c1), rs, payload, postQuantum)
    }

    // ------------------------------------------------------------------ Noise primitives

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
            // Android (Conscrypt) uses the first name, the desktop JVM (tests) the second.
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

/** Length-prefixed messages (2 bytes, big-endian) over a socket. */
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

/** Encrypted and authenticated channel after the handshake. Thread-safe for writes. */
class SecureChannel internal constructor(
    private val socket: Socket,
    private val io: FrameIO,
    private val send: Noise.CipherState,
    private val recv: Noise.CipherState,
) {
    private val writeLock = Any()
    private val empty = ByteArray(0)

    /** Maximum plaintext per frame. */
    val maxPlaintext = Noise.MAX_MESSAGE - 16

    fun send(plaintext: ByteArray) = synchronized(writeLock) {
        io.write(send.encrypt(empty, plaintext))
    }

    fun receive(): ByteArray = recv.decrypt(empty, io.read())

    fun close() = runCatching { socket.close() }
}
