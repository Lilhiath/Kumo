package app.kumo.desktop.account

import app.kumo.desktop.SecretVault
import com.example.tuio.crypto.KeyPair
import com.example.tuio.crypto.Onion
import com.example.tuio.link.LinkProtocol
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.X25519

/**
 * Identity of the desktop account ("new account" mode): an independent Kumo node.
 *
 * Only the HIDDEN identity exists here: the desktop is always reached through Tor and never makes
 * direct connections (the phone's FAST mode would reveal the computer's IP, which on a work or
 * shared network is exactly what must not leak). Keys are sealed in the [SecretVault].
 */
class DesktopIdentity private constructor(
    name: String,
    private val noisePrivate: ByteArray,
    private val onionSeedBytes: ByteArray,
    val onionPublicKey: ByteArray,
    private val vault: SecretVault,
) {
    /** The name contacts see: sent inside the encrypted channel at every connection. */
    @Volatile var name: String = name
        private set

    /** A new name, from the next connection on (keys and address stay the same). */
    @Synchronized
    fun rename(newName: String) {
        val clean = cleanName(newName)
        require(clean.isNotEmpty())
        val f = LinkProtocol.decode(checkNotNull(vault.read(FILE)) { "identity unreadable" }).toMutableMap()
        f["name"] = clean
        vault.write(FILE, LinkProtocol.encode(f))
        name = clean
    }

    /**
     * Ed25519 key that signs my group messages (as the phone's groupSigningPublicKey): any member
     * can relay them, nobody can alter or forge them. Created at first use, sealed in the vault.
     */
    private val groupSigner: Pair<ByteArray, ByteArray> by lazy {
        vault.read(GSIGN_FILE)?.let { b ->
            runCatching {
                val f = LinkProtocol.decode(b)
                LinkProtocol.unb64(f.getValue("seed")).also { require(it.size == 32) } to
                    LinkProtocol.unb64(f.getValue("pub")).also { require(it.size == 32) }
            }.getOrNull()
        } ?: Ed25519Sign.KeyPair.newKeyPair().let { kp ->
            vault.write(GSIGN_FILE, LinkProtocol.encode(mapOf("v" to "1", "seed" to LinkProtocol.b64(kp.privateKey), "pub" to LinkProtocol.b64(kp.publicKey))))
            kp.privateKey to kp.publicKey
        }
    }

    fun groupSigningPublicKey(): ByteArray = groupSigner.second.copyOf()

    fun signGroupMessage(data: ByteArray): ByteArray = Ed25519Sign(groupSigner.first).sign(data)

    /** X25519 key for the Noise handshakes. */
    val noise: KeyPair get() = KeyPair(X25519.publicFromPrivate(noisePrivate), noisePrivate)

    /** Seed of the onion service key, handed only to the local Tor process. */
    fun onionSeed(): ByteArray = onionSeedBytes.copyOf()

    val onionAddress: String get() = Onion.address(onionPublicKey)

    companion object {
        private const val FILE = "account.identity"
        private const val GSIGN_FILE = "account.gsign"
        const val MAX_NAME = 40

        fun exists(vault: SecretVault) = vault.read(FILE) != null

        fun load(vault: SecretVault): DesktopIdentity? {
            val f = LinkProtocol.decode(vault.read(FILE) ?: return null)
            return runCatching {
                DesktopIdentity(
                    f.getValue("name"),
                    LinkProtocol.unb64(f.getValue("x25519")).also { require(it.size == 32) },
                    LinkProtocol.unb64(f.getValue("onion.seed")).also { require(it.size == 32) },
                    LinkProtocol.unb64(f.getValue("onion.pub")).also { require(it.size == 32) },
                    vault,
                )
            }.getOrNull()
        }

        /** Creates the account's keys (never overwrites an existing identity). */
        fun create(vault: SecretVault, name: String): DesktopIdentity {
            check(!exists(vault)) { "identity already exists" }
            val clean = cleanName(name)
            require(clean.isNotEmpty())
            val onion = Ed25519Sign.KeyPair.newKeyPair()
            val id = DesktopIdentity(clean, X25519.generatePrivateKey(), onion.privateKey, onion.publicKey, vault)
            vault.write(
                FILE,
                LinkProtocol.encode(mapOf(
                    "v" to "1",
                    "name" to clean,
                    "x25519" to LinkProtocol.b64(id.noisePrivate),
                    "onion.seed" to LinkProtocol.b64(id.onionSeedBytes),
                    "onion.pub" to LinkProtocol.b64(id.onionPublicKey),
                )),
            )
            return id
        }

        /** Shown to contacts: no control or bidi-override characters, bounded length. */
        fun cleanName(s: String): String = s.filter { !it.isISOControl() && it !in BIDI }.trim().take(MAX_NAME)

        private val BIDI = setOf('‪', '‫', '‬', '‭', '‮', '⁦', '⁧', '⁨', '⁩', '‎', '‏')
    }
}
