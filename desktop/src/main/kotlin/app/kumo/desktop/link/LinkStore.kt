package app.kumo.desktop.link

import app.kumo.desktop.SecretVault
import com.example.tuio.crypto.KeyPair
import com.example.tuio.link.LinkProtocol
import com.google.crypto.tink.subtle.X25519

/** The phone this computer is linked to. */
class PhoneLink(val publicKey: ByteArray, val onionKey: ByteArray, val name: String)

/**
 * Local state of the linked mode: this computer's device key and the linked phone, encrypted at
 * rest in the [SecretVault]. Files from versions before encryption are sealed at first read.
 */
class LinkStore(private val vault: SecretVault) {

    /** X25519 key that identifies this computer to the phone (created on first use). */
    @get:Synchronized
    val deviceKey: KeyPair get() {
        val priv = load(KEY_FILE)?.takeIf { it.size == 32 }
            ?: X25519.generatePrivateKey().also { vault.write(KEY_FILE, it) }
        return KeyPair(X25519.publicFromPrivate(priv), priv)
    }

    fun phone(): PhoneLink? = runCatching {
        val f = LinkProtocol.decode(load(LINK_FILE)!!)
        PhoneLink(LinkProtocol.unb64(f.getValue("key")), LinkProtocol.unb64(f.getValue("onion")), f["name"] ?: "Kumo")
    }.getOrNull()

    fun save(phone: PhoneLink) = vault.write(
        LINK_FILE,
        LinkProtocol.encode(
            mapOf("key" to LinkProtocol.b64(phone.publicKey), "onion" to LinkProtocol.b64(phone.onionKey), "name" to phone.name)
        ),
    )

    /** Forgets the phone and the device key: a new link starts from a new identity. */
    fun unlink() {
        vault.delete(LINK_FILE)
        vault.delete(KEY_FILE)
    }

    /** Sealed content, or a plaintext file from before encryption: sealed now and returned. */
    private fun load(name: String): ByteArray? = vault.read(name) ?: vault.readLegacyPlain(name)?.also { vault.write(name, it) }

    private companion object {
        const val KEY_FILE = "device.key"
        const val LINK_FILE = "phone.link"
    }
}
