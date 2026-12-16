package com.example.tuio.crypto

import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import java.io.IOException
import java.security.SecureRandom

/**
 * ML-KEM-768 (NIST FIPS 203), the post-quantum key exchange added to the Noise handshake.
 * BouncyCastle's lightweight API: pure Java, identical on every Android version (the platform
 * providers don't offer ML-KEM on Android 9-15).
 */
internal object MlKem {
    const val EK_LEN = 1184
    const val CT_LEN = 1088
    private val params = MLKEMParameters.ml_kem_768
    private val random = SecureRandom()

    /** Ephemeral key pair: used for one handshake only, then dropped. */
    class KeyPair internal constructor(val encapsulationKey: ByteArray, private val dk: MLKEMPrivateKeyParameters) {
        /** Shared secret (32 bytes). A wrong ciphertext gives a different secret, never an error (FIPS 203). */
        fun decapsulate(ct: ByteArray): ByteArray = MLKEMExtractor(dk).extractSecret(ct)
    }

    fun generate(): KeyPair {
        val kp = MLKEMKeyPairGenerator().apply { init(MLKEMKeyGenerationParameters(random, params)) }.generateKeyPair()
        return KeyPair((kp.public as MLKEMPublicKeyParameters).encoded, kp.private as MLKEMPrivateKeyParameters)
    }

    /** (ciphertext to send, shared secret). Invalid key from the network → IOException. */
    fun encapsulate(encapsulationKey: ByteArray): Pair<ByteArray, ByteArray> {
        if (encapsulationKey.size != EK_LEN) throw IOException("Chiave ML-KEM non valida")
        val enc = try {
            MLKEMGenerator(random).generateEncapsulated(MLKEMPublicKeyParameters(params, encapsulationKey))
        } catch (e: RuntimeException) {
            throw IOException("Chiave ML-KEM non valida", e)
        }
        return enc.encapsulation to enc.secret
    }
}
