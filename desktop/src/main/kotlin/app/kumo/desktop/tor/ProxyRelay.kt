package app.kumo.desktop.tor

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * A local stand-in for a proxy that needs a user name and password. Tor passes its proxy to the
 * bridge transports as a URL with the credentials written in it unescaped: a password with a
 * space, '@', ':', '/' or '%' makes lyrebird fail. So Tor (and lyrebird) are given this relay on
 * 127.0.0.1 with a random, URL-safe credential, and the relay adds the real one towards the
 * organisation's proxy (HTTP CONNECT with Basic, or SOCKS5 with user name and password).
 *
 * Only clients that know the random credential get through (other programs on this computer can't
 * borrow the user's proxy account); the real password stays in Kumo's memory, it never reaches
 * Tor, lyrebird or their environment. Each connection is only a CONNECT tunnel: bytes are copied,
 * never read.
 */
class ProxyRelay(private val upstream: ProxyServer, private val user: String, private val password: String) : AutoCloseable {
    private val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16) }
    private val open = AtomicInteger()

    /** What Tor is told to use: this relay, with the random credential. */
    val local = ProxyServer(ProxyType.HTTP, "127.0.0.1", server.localPort)
    val localUser = "kumo"
    val localPassword: String = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val expected = "Basic " + Base64.getEncoder().encodeToString("$localUser:$localPassword".toByteArray())

    init {
        Thread({
            while (!server.isClosed) {
                val c = runCatching { server.accept() }.getOrNull() ?: break
                if (open.incrementAndGet() > MAX_CONNECTIONS) { open.decrementAndGet(); runCatching { c.close() }; continue }
                Thread({ try { handle(c) } finally { open.decrementAndGet() } }, "proxy-relay-conn").apply { isDaemon = true }.start()
            }
        }, "proxy-relay").apply { isDaemon = true }.start()
    }

    private fun handle(c: Socket) {
        runCatching {
            c.use {
                c.soTimeout = HANDSHAKE_MS
                val input = c.getInputStream()
                val out = c.getOutputStream()
                val request = line(input)
                val headers = generateSequence { line(input).takeIf { it.isNotEmpty() } }.take(50).toList()
                val parts = request.split(' ')
                val target = parts.getOrNull(1).orEmpty()
                val auth = headers.firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }?.substringAfter(':')?.trim()
                if (parts.size != 3 || parts[0] != "CONNECT" || !constantEquals(auth.orEmpty(), expected)) {
                    out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"kumo\"\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    return@use
                }
                val sep = target.lastIndexOf(':')
                val host = target.substring(0, maxOf(sep, 0)).removePrefix("[").removeSuffix("]")
                val port = target.substring(sep + 1).toIntOrNull()
                if (sep <= 0 || port == null || port !in 1..65535 || Proxies.host(host) == null) {
                    out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    return@use
                }
                val up = try { openUpstream(host, port) } catch (e: IOException) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    return@use
                }
                up.use {
                    out.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); out.flush()
                    c.soTimeout = 0; up.soTimeout = 0
                    val back = Thread { pipe(up.getInputStream(), out) }.apply { isDaemon = true; start() }
                    pipe(input, up.getOutputStream())
                    back.join()
                }
            }
        }
    }

    /** A tunnel to [host]:[port] through the organisation's proxy, with the real credentials. */
    private fun openUpstream(host: String, port: Int): Socket {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(upstream.host, upstream.port), HANDSHAKE_MS)
            s.soTimeout = HANDSHAKE_MS
            val input = s.getInputStream()
            val out = s.getOutputStream()
            val target = (if (':' in host) "[$host]" else host) + ":" + port
            when (upstream.type) {
                ProxyType.HTTP -> {
                    val basic = Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.ISO_8859_1))
                    out.write("CONNECT $target HTTP/1.1\r\nHost: $target\r\nProxy-Authorization: Basic $basic\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    val status = line(input)
                    while (line(input).isNotEmpty()) Unit
                    if (status.split(' ').getOrNull(1) != "200") throw IOException("proxy: $status")
                }
                ProxyType.SOCKS5 -> socks5(input, out, host, port)
                ProxyType.SOCKS4 -> throw IOException("SOCKS4 has no password")
            }
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e as? IOException ?: IOException(e)
        }
    }

    /** SOCKS5 (RFC 1928) with user name and password (RFC 1929), the target by name or address. */
    private fun socks5(input: InputStream, out: OutputStream, host: String, port: Int) {
        out.write(byteArrayOf(5, 1, 2)); out.flush()
        if (input.read() != 5 || input.read() != 2) throw IOException("socks: no user/password method")
        val u = user.toByteArray(Charsets.ISO_8859_1)
        val p = password.toByteArray(Charsets.ISO_8859_1)
        out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p); out.flush()
        if (input.read() != 1 || input.read() != 0) throw IOException("socks: login refused")
        val ip = if (host.all { it.isDigit() || it == '.' } || ':' in host) runCatching { InetAddress.getByName(host).address }.getOrNull() else null
        val addr = when {
            ip != null && ip.size == 4 -> byteArrayOf(1) + ip
            ip != null -> byteArrayOf(4) + ip
            else -> host.toByteArray(Charsets.US_ASCII).let { byteArrayOf(3, it.size.toByte()) + it }
        }
        out.write(byteArrayOf(5, 1, 0) + addr + byteArrayOf((port shr 8).toByte(), port.toByte())); out.flush()
        if (input.read() != 5 || input.read() != 0) throw IOException("socks: connect refused")
        input.read()
        val skip = when (input.read()) { 1 -> 4; 4 -> 16; 3 -> input.read(); else -> throw IOException("socks: bad reply") } + 2
        repeat(skip) { if (input.read() < 0) throw IOException("socks: short reply") }
    }

    override fun close() { runCatching { server.close() } }

    private companion object {
        const val MAX_CONNECTIONS = 64
        const val HANDSHAKE_MS = 30_000

        /** One header line (ASCII, CRLF), at most 8 KB. */
        fun line(input: InputStream): String {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) { if (sb.isEmpty()) throw IOException("closed"); return sb.toString() }
                if (b == '\n'.code) return sb.toString().removeSuffix("\r")
                if (sb.length > 8_192) throw IOException("line too long")
                sb.append(b.toChar())
            }
        }

        fun pipe(i: InputStream, o: OutputStream) {
            runCatching {
                val buf = ByteArray(16_384)
                while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); o.flush() }
            }
            runCatching { o.close() }
        }

        fun constantEquals(a: String, b: String): Boolean =
            java.security.MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
    }
}
