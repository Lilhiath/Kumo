package com.example.tuio.net

import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** Connessione tramite il proxy SOCKS5 di Tor (il nome .onion viene risolto da Tor, mai in locale). */
fun socksConnect(proxyPort: Int, host: String, port: Int, timeoutMs: Int): Socket {
    val socket = Socket()
    try {
        socket.connect(InetSocketAddress("127.0.0.1", proxyPort), 10_000)
        socket.soTimeout = timeoutMs
        val out = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())

        out.write(byteArrayOf(5, 1, 0)) // SOCKS5, 1 metodo: nessuna autenticazione
        out.flush()
        val greeting = ByteArray(2).also { input.readFully(it) }
        if (greeting[0].toInt() != 5 || greeting[1].toInt() != 0) throw IOException("Proxy SOCKS non valido")

        val hostBytes = host.toByteArray(Charsets.US_ASCII)
        out.write(byteArrayOf(5, 1, 0, 3, hostBytes.size.toByte()) + hostBytes +
            byteArrayOf((port shr 8).toByte(), port.toByte()))
        out.flush()
        val head = ByteArray(4).also { input.readFully(it) }
        if (head[1].toInt() != 0) throw IOException("Contatto non raggiungibile via Tor (codice ${head[1]})")
        val skip = when (head[3].toInt()) {
            1 -> 4
            4 -> 16
            3 -> input.readUnsignedByte()
            else -> throw IOException("Risposta SOCKS non valida")
        }
        input.readFully(ByteArray(skip + 2))
        return socket
    } catch (e: Exception) {
        runCatching { socket.close() }
        throw e
    }
}

/** Connessione TCP diretta (solo modalità Veloce). */
fun directConnect(endpoint: String, timeoutMs: Int): Socket {
    val sep = endpoint.lastIndexOf(':')
    val host = endpoint.substring(0, sep).removePrefix("[").removeSuffix("]")
    val port = endpoint.substring(sep + 1).toInt()
    val socket = Socket()
    try {
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        return socket
    } catch (e: Exception) {
        runCatching { socket.close() }
        throw e
    }
}

/**
 * Indirizzi a cui questo telefono è raggiungibile direttamente: IPv4 della rete locale e IPv6
 * globali. Vengono comunicati SOLO ai contatti Veloci, dentro il canale cifrato.
 */
fun localEndpoints(port: Int): List<String> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
        .flatMap { it.inetAddresses.toList() }
        .mapNotNull { addr ->
            when {
                addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress -> null
                addr is Inet4Address -> "${addr.hostAddress}:$port"
                addr is Inet6Address && !addr.isSiteLocalAddress ->
                    "[${addr.hostAddress?.substringBefore('%')}]:$port"
                else -> null
            }
        }
        .distinct()
        .take(6)
}.getOrDefault(emptyList())
