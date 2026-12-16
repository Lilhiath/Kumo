package app.kumo.desktop.tor

import com.google.crypto.tink.subtle.Ed25519Sign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * End-to-end check of Tor on this computer: publishes a throwaway onion service pointing at a local
 * echo socket, then reaches it through Tor's SOCKS port. Success means both directions work
 * (outgoing circuits and being reachable as an onion service), which is what Kumo needs.
 */
object OnionSelfCheck {

    /** Returns the elapsed milliseconds, or throws with the reason. */
    suspend fun run(tor: TorRuntime, timeoutMs: Long = 180_000): Long = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val keys = Ed25519Sign.KeyPair.newKeyPair()
        ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true, name = "onion-echo") {
                runCatching {
                    while (true) server.accept().use { s -> s.getOutputStream().write(s.getInputStream().read()) }
                }
            }
            val address = tor.publish(keys.privateKey, keys.publicKey, server.localPort)
            val probe = (1..255).random()
            var last: Exception? = null
            try { while (System.currentTimeMillis() - started < timeoutMs) {
                try {
                    Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", tor.socksPort))).use { s ->
                        s.soTimeout = 30_000
                        s.connect(InetSocketAddress.createUnresolved(address, TorRuntime.VIRTUAL_PORT), 60_000)
                        s.getOutputStream().write(probe)
                        check(s.getInputStream().read() == probe) { "risposta sbagliata" }
                    }
                    return@withContext System.currentTimeMillis() - started
                } catch (e: Exception) {
                    last = e
                    Thread.sleep(3_000)
                }
            } } finally { tor.unpublish(address) }
            throw IllegalStateException("Onion non raggiungibile: ${last?.message}")
        }
    }
}
