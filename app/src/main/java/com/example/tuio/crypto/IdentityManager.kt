package com.example.tuio.crypto

import com.example.tuio.data.ConnectionMode
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.X25519

/** An X25519 key pair used as a cryptographic identity. */
class KeyPair(val publicKey: ByteArray, internal val privateKey: ByteArray)

/**
 * Manages the user's identities.
 *
 * There are TWO completely separate identities, one per connection mode, each with:
 * - an X25519 key (Noise authentication)
 * - an Ed25519 key for its own .onion address
 *
 * Keeping them separate prevents an "Invisible" contact from linking your identity to the one
 * used with "Fast" contacts (who can see your IP).
 */
class IdentityManager(private val vault: KeyVault) {

    val hasIdentity: Boolean get() = vault.contains(key(ConnectionMode.FAST, "x25519"))

    var displayName: String
        get() = vault.get(K_NAME)?.decodeToString().orEmpty()
        set(value) = vault.put(K_NAME, value.encodeToByteArray())

    // ---------------------------------------------------------------- Profile photo (optional)

    /**
     * My profile photo: JPEG already cropped to the circle and downscaled (null = none). Encrypted in
     * the KeyVault like the name, so it is included in the encrypted backup (prefix "id.").
     */
    var profilePhoto: ByteArray?
        get() = vault.get(K_PHOTO)?.takeIf { it.isNotEmpty() }
        set(value) = vault.put(K_PHOTO, value ?: ByteArray(0))

    /** When I last changed the photo or the sharing choice (0 = never): contacts compare it with theirs. */
    var profilePhotoTs: Long
        get() = vault.get(K_PHOTO_TS)?.decodeToString()?.toLongOrNull() ?: 0L
        set(value) = vault.put(K_PHOTO_TS, value.toString().encodeToByteArray())

    /** The photo is sent to my contacts (on by default; when off it stays on this phone only). */
    var shareProfilePhoto: Boolean
        get() = vault.get(K_PHOTO_SHARE)?.decodeToString() != "0"
        set(value) = vault.put(K_PHOTO_SHARE, (if (value) "1" else "0").encodeToByteArray())

    /** Creates the missing keys (first launch). Idempotent. */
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

    /** Ed25519 public key of this identity's onion service (= .onion address). */
    fun onionPublicKey(mode: ConnectionMode): ByteArray = requireNotNull(vault.get(key(mode, "onion.pub")))

    /** Private seed of the onion service, handed only to the local Tor process. */
    fun onionSeed(mode: ConnectionMode): ByteArray = requireNotNull(vault.get(key(mode, "onion.seed")))

    // ---------------------------------------------------------------- Group message signing

    /**
     * Ed25519 key I sign my group messages with: other members can relay them (so they reach
     * everyone sooner) but cannot alter them or forge messages in my name. Separate from the Noise
     * and .onion keys; created on first use, stored encrypted (and included in the backup: prefix "id.").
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
