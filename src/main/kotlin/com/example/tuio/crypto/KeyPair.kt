package com.example.tuio.crypto

/**
 * An X25519 key pair used as a cryptographic identity. Same shape as the phone app's (there it
 * lives in IdentityManager.kt, which also has Android-only code): the shared Noise.kt uses it.
 */
class KeyPair(val publicKey: ByteArray, internal val privateKey: ByteArray)
