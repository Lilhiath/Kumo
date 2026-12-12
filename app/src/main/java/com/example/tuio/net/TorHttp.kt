package com.example.tuio.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Minimal HTTPS GET that ALWAYS goes through Tor (map tiles, place search).
 *
 * - The host name is handed to Tor (SOCKS5 with domain name, [socksConnect]): never resolved
 *   locally, so not even the phone's DNS learns which service is used.
 * - The server's certificate and name are checked as for any HTTPS connection.
 * - No cookies, no cache, no Referer; a fixed User-Agent that names only the app (required by
 *   OpenStreetMap's usage policies, without anything about the user).
 * - Tor is started with IsolateDestAddr: each server gets its own circuit.
 */
class TorHttp(private val tor: TorRuntime) {

    class HttpError(val code: Int) : IOException("HTTP $code")

    /** Is Tor ready (otherwise [get] fails right away)? */
    val ready: Boolean get() = tor.socksPort != null

    suspend fun get(url: String, maxBytes: Int, accept: String = "*/*", language: String? = null): ByteArray =
        withContext(Dispatchers.IO) {
            val u = java.net.URL(url)
            if (u.protocol != "https") throw IOException("Solo HTTPS")
            val port = if (u.port > 0) u.port else 443
            val ssl = open(u.host, port)
            try {
                send(ssl, u.host, u.file.ifEmpty { "/" }, accept, language, keepAlive = false)
                readResponse(BufferedInputStream(ssl.inputStream), maxBytes)
            } finally {
                runCatching { ssl.close() }
            }
        }

    /**
     * HTTPS connection to one host kept open for many requests in a row (map tiles). Over Tor
     * every new connection costs several round trips (stream to the exit, TLS handshake), often
     * more than the download itself: reusing it makes each further tile a single round trip.
     * One request at a time; a connection closed by the server is reopened once, transparently.
     */
    inner class KeepAlive(private val host: String, private val port: Int = 443) : java.io.Closeable {
        private var ssl: SSLSocket? = null
        private var input: BufferedInputStream? = null

        suspend fun get(path: String, maxBytes: Int, accept: String = "*/*"): ByteArray = withContext(Dispatchers.IO) {
            val reused = ssl != null
            try {
                request(path, maxBytes, accept)
            } catch (e: IOException) {
                close()
                // An idle connection the server has meanwhile closed: one more try on a new one.
                if (!reused || e is HttpError) throw e
                request(path, maxBytes, accept)
            }
        }

        private fun connect(): SSLSocket {
            val s = open(host, port)
            ssl = s
            input = BufferedInputStream(s.inputStream)
            return s
        }

        private fun request(path: String, maxBytes: Int, accept: String): ByteArray {
            val s = ssl ?: connect()
            send(s, host, path, accept, null, keepAlive = true)
            val (body, reusable) = readResponseKeepAlive(input!!, maxBytes)
            if (!reusable) close()
            return body
        }

        override fun close() {
            runCatching { ssl?.close() }
            ssl = null
            input = null
        }
    }

    /** TLS connection through Tor (the name is resolved by Tor), certificate and name checked. */
    private fun open(host: String, port: Int): SSLSocket {
        val socks = tor.socksPort ?: throw IOException("Tor non pronto")
        val raw = socksConnect(socks, host, port, TIMEOUT_MS)
        try {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
            ssl.sslParameters = ssl.sslParameters.apply { serverNames = listOf(SNIHostName(host)) }
            ssl.soTimeout = TIMEOUT_MS
            ssl.startHandshake()
            // Certificate chain is checked in the handshake; the name is checked here.
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                throw IOException("Certificato non valido per $host")
            }
            return ssl
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    private fun send(ssl: SSLSocket, host: String, path: String, accept: String, language: String?, keepAlive: Boolean) {
        val request = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append("\r\n")
            append("User-Agent: ").append(USER_AGENT).append("\r\n")
            append("Accept: ").append(accept).append("\r\n")
            if (language != null) append("Accept-Language: ").append(language).append("\r\n")
            append("Accept-Encoding: identity\r\n")
            append(if (keepAlive) "Connection: keep-alive\r\n\r\n" else "Connection: close\r\n\r\n")
        }
        ssl.outputStream.apply { write(request.toByteArray(Charsets.US_ASCII)); flush() }
    }

    companion object {
        private const val TIMEOUT_MS = 30_000
        val USER_AGENT = "Kumo/${com.example.tuio.BuildConfig.VERSION_NAME} (+https://github.com/Lilhiath/Kumo)"

        /** Status line, headers, then the body (Content-Length, chunked, or until closed). */
        internal fun readResponse(input: InputStream, maxBytes: Int): ByteArray = readResponseKeepAlive(input, maxBytes).first

        /**
         * As [readResponse], plus whether the connection can carry another request (body with a
         * known end and no "Connection: close" from the server).
         */
        internal fun readResponseKeepAlive(input: InputStream, maxBytes: Int): Pair<ByteArray, Boolean> {
            val status = readLine(input) ?: throw IOException("Risposta vuota")
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("Risposta non valida")
            var length = -1L
            var chunked = false
            var close = status.startsWith("HTTP/1.0")
            while (true) {
                val line = readLine(input) ?: throw IOException("Intestazioni incomplete")
                if (line.isEmpty()) break
                val sep = line.indexOf(':')
                if (sep <= 0) continue
                val name = line.substring(0, sep).trim().lowercase()
                val value = line.substring(sep + 1).trim()
                when (name) {
                    "content-length" -> length = value.toLongOrNull() ?: -1
                    "transfer-encoding" -> chunked = value.contains("chunked", ignoreCase = true)
                    "connection" -> close = value.contains("close", ignoreCase = true)
                }
            }
            if (code != 200) throw HttpError(code)
            if (length > maxBytes) throw IOException("Risposta troppo grande")
            val out = ByteArrayOutputStream()
            when {
                chunked -> while (true) {
                    val sizeLine = readLine(input) ?: throw IOException("Blocco incompleto")
                    val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("Blocco non valido")
                    if (size == 0) {
                        // Trailers, up to the empty line: the connection is then clean for the next response.
                        while (true) { if (readLine(input).isNullOrEmpty()) break }
                        break
                    }
                    if (out.size() + size > maxBytes) throw IOException("Risposta troppo grande")
                    copy(input, out, size.toLong())
                    readLine(input) // CRLF after the chunk
                }
                length >= 0 -> copy(input, out, length)
                else -> {
                    val buf = ByteArray(8_192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > maxBytes) throw IOException("Risposta troppo grande")
                        out.write(buf, 0, n)
                    }
                }
            }
            return out.toByteArray() to (!close && (chunked || length >= 0))
        }

        private fun copy(input: InputStream, out: ByteArrayOutputStream, count: Long) {
            val buf = ByteArray(8_192)
            var left = count
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw IOException("Risposta interrotta")
                out.write(buf, 0, n)
                left -= n
            }
        }

        /** One header line (ASCII, CRLF), at most 8 KB; null = stream ended. */
        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) return sb.toString().removeSuffix("\r")
                if (sb.length > 8_192) throw IOException("Intestazione troppo lunga")
                sb.append(b.toChar())
            }
        }
    }
}
