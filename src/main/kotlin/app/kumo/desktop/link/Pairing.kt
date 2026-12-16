package app.kumo.desktop.link

import app.kumo.desktop.tor.TorRuntime
import com.example.tuio.crypto.Noise
import com.example.tuio.link.LinkProtocol
import com.google.crypto.tink.subtle.Ed25519Sign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom

/** What this computer tells the phone about itself. */
object ThisComputer {
    val name: String get() = (System.getenv("COMPUTERNAME") ?: System.getenv("HOSTNAME")
        ?: runCatching { InetAddress.getLocalHost().hostName }.getOrNull())?.take(40)?.takeIf { it.isNotBlank() } ?: "Computer"

    val platform: String get() {
        val os = System.getProperty("os.name").lowercase()
        return when {
            os.startsWith("windows") -> "Windows"
            os.contains("mac") -> "macOS"
            else -> "Linux"
        }
    }
}

/**
 * One pairing attempt: a temporary onion service waits for the phone that scans [qr].
 * [await] returns the linked phone; [close] cancels (the onion is removed in any case).
 */
class Pairing private constructor(
    private val tor: TorRuntime,
    private val store: LinkStore,
    private val server: ServerSocket,
    private val address: String,
    val qr: LinkProtocol.Qr,
) : AutoCloseable {

    suspend fun await(): PhoneLink = withContext(Dispatchers.IO) {
        while (true) {
            val socket = runInterruptible { server.accept() }
            socket.soTimeout = 60_000
            var phone: PhoneLink? = null
            val result = runCatching {
                Noise.respond(socket, store.deviceKey) { remoteStatic, payload ->
                    val f = LinkProtocol.decode(payload)
                    val onion = f["onion"]?.let { runCatching { LinkProtocol.unb64(it) }.getOrNull() }
                    if (f["t"] != LinkProtocol.T_PAIR || !LinkProtocol.secretMatches(qr.secret, f["secret"]) || onion?.size != 32) {
                        null
                    } else {
                        phone = PhoneLink(remoteStatic, onion, f["name"]?.take(40)?.ifBlank { null } ?: "Kumo")
                        LinkProtocol.encode(
                            mapOf("t" to LinkProtocol.T_PAIRED, "name" to ThisComputer.name, "platform" to ThisComputer.platform)
                        )
                    }
                }
            }.getOrNull()
            val p = phone
            if (result == null || p == null) { runCatching { socket.close() }; continue } // not our phone: keep waiting
            try {
                // The phone stored us: only now we store it too.
                if (LinkProtocol.decode(result.channel.receive())["t"] != LinkProtocol.T_PAIR_OK) throw IOException("Conferma mancante")
                store.save(p)
                return@withContext p
            } finally {
                result.channel.close()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    override fun close() {
        runCatching { server.close() }
        kotlinx.coroutines.runBlocking { runCatching { tor.unpublish(address) } }
    }

    companion object {
        /** Publishes the temporary onion and prepares the QR (Tor must be online). */
        suspend fun start(tor: TorRuntime, store: LinkStore): Pairing = withContext(Dispatchers.IO) {
            val onion = Ed25519Sign.KeyPair.newKeyPair()
            val secret = ByteArray(LinkProtocol.SECRET_LEN).also { SecureRandom().nextBytes(it) }
            val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
            try {
                val address = tor.publish(onion.privateKey, onion.publicKey, server.localPort)
                Pairing(tor, store, server, address, LinkProtocol.Qr(store.deviceKey.publicKey, onion.publicKey, secret))
            } catch (e: Exception) {
                server.close()
                throw e
            }
        }
    }
}
