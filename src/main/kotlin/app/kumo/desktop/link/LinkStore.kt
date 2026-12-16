package app.kumo.desktop.link

import com.example.tuio.crypto.KeyPair
import com.example.tuio.link.LinkProtocol
import com.google.crypto.tink.subtle.X25519
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** The phone this computer is linked to. */
class PhoneLink(val publicKey: ByteArray, val onionKey: ByteArray, val name: String)

/**
 * Local state of the linked mode: this computer's device key and the linked phone.
 * TODO before release: encrypt at rest with the OS key store (DPAPI / Keychain / libsecret);
 * for now the files are only readable by the user.
 */
class LinkStore(private val dir: File) {
    private val keyFile get() = File(dir, "device.key")
    private val linkFile get() = File(dir, "phone.link")

    /** X25519 key that identifies this computer to the phone (created on first use). */
    @get:Synchronized
    val deviceKey: KeyPair get() {
        val priv = keyFile.takeIf { it.length() == 32L }?.readBytes()
            ?: X25519.generatePrivateKey().also { write(keyFile, it) }
        return KeyPair(X25519.publicFromPrivate(priv), priv)
    }

    fun phone(): PhoneLink? = runCatching {
        val f = LinkProtocol.decode(linkFile.readBytes())
        PhoneLink(LinkProtocol.unb64(f.getValue("key")), LinkProtocol.unb64(f.getValue("onion")), f["name"] ?: "Kumo")
    }.getOrNull()

    fun save(phone: PhoneLink) = write(
        linkFile,
        LinkProtocol.encode(
            mapOf("key" to LinkProtocol.b64(phone.publicKey), "onion" to LinkProtocol.b64(phone.onionKey), "name" to phone.name)
        ),
    )

    /** Forgets the phone and the device key: a new link starts from a new identity. */
    fun unlink() {
        linkFile.delete()
        keyFile.delete()
    }

    private fun write(file: File, bytes: ByteArray) {
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeBytes(bytes)
        runCatching { Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------")) }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }
}
