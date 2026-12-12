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
            val host = u.host
            val port = if (u.port > 0) u.port else 443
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
                val path = u.file.ifEmpty { "/" }
                val request = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(host).append("\r\n")
                    append("User-Agent: ").append(USER_AGENT).append("\r\n")
                    append("Accept: ").append(accept).append("\r\n")
                    if (language != null) append("Accept-Language: ").append(language).append("\r\n")
                    append("Accept-Encoding: identity\r\n")
                    append("Connection: close\r\n\r\n")
                }
                ssl.outputStream.apply { write(request.toByteArray(Charsets.US_ASCII)); flush() }
                readResponse(BufferedInputStream(ssl.inputStream), maxBytes)
            } finally {
                runCatching { raw.close() }
            }
        }

    companion object {
        private const val TIMEOUT_MS = 30_000
        val USER_AGENT = "Kumo/${com.example.tuio.BuildConfig.VERSION_NAME} (+https://github.com/Lilhiath/Kumo)"

        /** Status line, headers, then the body (Content-Length, chunked, or until closed). */
        internal fun readResponse(input: InputStream, maxBytes: Int): ByteArray {
            val status = readLine(input) ?: throw IOException("Risposta vuota")
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("Risposta non valida")
            var length = -1L
            var chunked = false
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
                }
            }
            if (code != 200) throw HttpError(code)
            if (length > maxBytes) throw IOException("Risposta troppo grande")
            val out = ByteArrayOutputStream()
            when {
                chunked -> while (true) {
                    val sizeLine = readLine(input) ?: throw IOException("Blocco incompleto")
                    val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("Blocco non valido")
                    if (size == 0) break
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
            return out.toByteArray()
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
