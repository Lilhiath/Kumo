package com.example.tuio.data

import android.webkit.MimeTypeMap
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Validation of EVERYTHING that comes from another phone. Even an authenticated contact can be
 * malicious or compromised: no remote data is used without going through here.
 */
object Sanitize {

    private val UUID_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val IPV6_REGEX = Regex("""^[0-9a-fA-F:.]{2,45}$""")

    /** Message id: canonical UUIDs only (prevents path traversal and injection in file names). */
    fun isValidId(id: String): Boolean = UUID_REGEX.matches(id)

    /**
     * Text to display (names): removes control and invisible formatting characters, including
     * direction overrides (U+202E…) used to disguise names and extensions.
     */
    fun displayText(text: String, max: Int): String =
        text.replace(Regex("\\s+"), " ") // first: newlines/tabs become spaces
            .filterNot { Character.getType(it).let { t -> t == Character.CONTROL.toInt() || t == Character.FORMAT.toInt() } }
            .trim()
            .take(max)

    /** Safe file name: no path separators, no leading ".", limited length. */
    fun fileName(name: String): String =
        displayText(name, 120)
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .trimStart('.')
            .ifBlank { "file" }

    /** MIME type inferred LOCALLY from the extension: the one declared by the sender is not trustworthy. */
    fun mimeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        // Voice message audio formats are fixed here: they don't depend on the phone's table.
        AUDIO_TYPES[ext]?.let { return it }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private val AUDIO_TYPES = mapOf("m4a" to "audio/mp4", "aac" to "audio/aac", "ogg" to "audio/ogg", "opus" to "audio/ogg")

    /**
     * Direct address announced by a Fast contact. Accepts only IP literals (never host names:
     * resolving them would make a DNS request outside Tor) and non-privileged ports, and rejects
     * loopback, multicast or unspecified addresses.
     */
    fun directEndpoint(endpoint: String): String? = runCatching {
        if (endpoint.length > 60) return null
        val sep = endpoint.lastIndexOf(':')
        if (sep <= 0) return null
        val hostPart = endpoint.substring(0, sep)
        val port = endpoint.substring(sep + 1).toInt()
        if (port !in 1024..65535) return null
        val literal = if (hostPart.startsWith("[") && hostPart.endsWith("]")) {
            hostPart.substring(1, hostPart.length - 1).takeIf { IPV6_REGEX.matches(it) && it.contains(':') }
        } else {
            hostPart.takeIf { h -> IPV4_REGEX.matchEntire(h)?.groupValues?.drop(1)?.all { it.toInt() in 0..255 } == true }
        } ?: return null
        val addr = InetAddress.getByName(literal) // IP literal: no DNS resolution
        if (addr !is Inet4Address && addr !is Inet6Address) return null
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) return null
        endpoint
    }.getOrNull()
}
