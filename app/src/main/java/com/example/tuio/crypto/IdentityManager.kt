package com.example.tuio.crypto

import com.example.tuio.data.ConnectionMode
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.X25519

/** Una coppia di chiavi X25519 usata come identità crittografica. */
class KeyPair(val publicKey: ByteArray, internal val privateKey: ByteArray)

/**
 * Gestisce le identità dell'utente.
 *
 * Ci sono DUE identità completamente separate, una per modalità di connessione, ognuna con:
 * - una chiave X25519 (autenticazione Noise)
 * - una chiave Ed25519 per il proprio indirizzo .onion
 *
 * Tenerle separate impedisce a un contatto "Invisibile" di collegare la tua identità a quella
 * usata con i contatti "Veloci" (che possono vedere il tuo IP).
 */
class IdentityManager(private val vault: KeyVault) {

    val hasIdentity: Boolean get() = vault.contains(key(ConnectionMode.FAST, "x25519"))

    var displayName: String
        get() = vault.get(K_NAME)?.decodeToString().orEmpty()
        set(value) = vault.put(K_NAME, value.encodeToByteArray())

    // ---------------------------------------------------------------- Foto profilo (facoltativa)

    /**
     * La mia foto profilo: JPEG già ritagliato nel cerchio e ridotto (null = nessuna). Cifrata nel
     * KeyVault come il nome, quindi inclusa nel backup cifrato (prefisso "id.").
     */
    var profilePhoto: ByteArray?
        get() = vault.get(K_PHOTO)?.takeIf { it.isNotEmpty() }
        set(value) = vault.put(K_PHOTO, value ?: ByteArray(0))

    /** Quando ho cambiato foto o scelta di condivisione l'ultima volta (0 = mai): i contatti la confrontano con la loro. */
    var profilePhotoTs: Long
        get() = vault.get(K_PHOTO_TS)?.decodeToString()?.toLongOrNull() ?: 0L
        set(value) = vault.put(K_PHOTO_TS, value.toString().encodeToByteArray())

    /** La foto arriva ai miei contatti (sì di default; spenta resta solo su questo telefono). */
    var shareProfilePhoto: Boolean
        get() = vault.get(K_PHOTO_SHARE)?.decodeToString() != "0"
        set(value) = vault.put(K_PHOTO_SHARE, (if (value) "1" else "0").encodeToByteArray())

    /** Crea le chiavi mancanti (primo avvio). Idempotente. */
    fun createIfMissing(name: String) {
        if (name.isNotBlank()) displayName = name
        for (mode in ConnectionMode.entries) {
            if (!vault.contains(key(mode, "x25519"))) vault.put(key(mode, "x25519"), X25519.generatePrivateKey())
            if (!vault.contains(key(mode, "onion.seed"))) {
                val kp = Ed25519Sign.KeyPair.newKeyPair()
                vault.put(key(mode, "onion.seed"), kp.privateKey)
                vault.put(key(mode, "onion.pub"), kp.publicKey)
            }
        }
    }

    fun identity(mode: ConnectionMode): KeyPair {
        val priv = requireNotNull(vault.get(key(mode, "x25519"))) { "Identità non ancora creata" }
        return KeyPair(X25519.publicFromPrivate(priv), priv)
    }

    /** Chiave pubblica Ed25519 dell'onion service di questa identità (= indirizzo .onion). */
    fun onionPublicKey(mode: ConnectionMode): ByteArray = requireNotNull(vault.get(key(mode, "onion.pub")))

    /** Seed privato dell'onion service, consegnato solo al processo Tor locale. */
    fun onionSeed(mode: ConnectionMode): ByteArray = requireNotNull(vault.get(key(mode, "onion.seed")))

    // ---------------------------------------------------------------- Firma dei messaggi di gruppo

    /**
     * Chiave Ed25519 con cui firmo i miei messaggi nei gruppi: gli altri membri possono ritrasmetterli
     * (per farli arrivare prima a tutti) ma non alterarli né inventarne a nome mio. Separata dalle
     * chiavi Noise e .onion; creata al primo uso, salvata cifrata (e inclusa nel backup: prefisso "id.").
     */
    @Synchronized
    fun groupSigningPublicKey(): ByteArray {
        vault.get(K_GSIGN_PUB)?.let { return it }
        val kp = Ed25519Sign.KeyPair.newKeyPair()
        vault.put(K_GSIGN_SEED, kp.privateKey)
        vault.put(K_GSIGN_PUB, kp.publicKey)
        return kp.publicKey
    }

    fun signGroupMessage(data: ByteArray): ByteArray {
        groupSigningPublicKey()
        return Ed25519Sign(requireNotNull(vault.get(K_GSIGN_SEED))).sign(data)
    }

    private fun key(mode: ConnectionMode, what: String) = "id.${mode.name.lowercase()}.$what"

    private companion object {
        const val K_NAME = "id.name"
        const val K_PHOTO = "id.photo"
        const val K_PHOTO_TS = "id.photo.ts"
        const val K_PHOTO_SHARE = "id.photo.share"
        const val K_GSIGN_SEED = "id.group.sign.seed"
        const val K_GSIGN_PUB = "id.group.sign.pub"
    }
}
