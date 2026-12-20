package app.kumo.desktop.account

import app.kumo.desktop.SecretVault
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

/**
 * Attachments of the desktop account, encrypted at rest with Tink's streaming AEAD
 * (AES-256-GCM-HKDF, 1 MiB segments: authenticated piece by piece, so files up to 100 MB never
 * sit in memory). Every file has its own random key, kept only in the encrypted message database:
 * deleting the row is enough to make the file unreadable ("crypto-shredding"), and the file is
 * also deleted.
 *
 * On-disk names are random: they reveal nothing about the chat or the original name.
 */
class AttachmentStore(dir: File) {
    private val dir = File(dir, "files").apply { mkdirs(); SecretVault.ownerOnly(this) }
    private val random = SecureRandom()

    class Sealed(val ref: String, val key: ByteArray)

    fun newSealed(): Sealed {
        val ref = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        return Sealed(ref, ByteArray(32).also(random::nextBytes))
    }

    /** Encrypting stream into a temporary file; [commit] makes it visible, [discard] removes it. */
    fun openOutput(s: Sealed): OutputStream {
        val part = part(s.ref)
        val out = part.outputStream()
        SecretVault.ownerOnly(part)
        return aead(s.key).newEncryptingStream(out, s.ref.toByteArray())
    }

    fun commit(ref: String) {
        val part = part(ref)
        check(part.renameTo(file(ref))) { "attachment not saved" }
    }

    fun discard(ref: String) { part(ref).delete() }

    /** Decrypting stream: fails (IOException) if the file was altered. */
    fun openInput(ref: String, key: ByteArray): InputStream =
        aead(key).newDecryptingStream(file(ref).inputStream(), ref.toByteArray())

    /** Random-access decrypting reader (videos): each 1 MiB segment is authenticated when read. */
    fun openSeekable(ref: String, key: ByteArray): java.nio.channels.SeekableByteChannel =
        aead(key).newSeekableDecryptingChannel(java.nio.file.Files.newByteChannel(file(ref).toPath()), ref.toByteArray())

    fun delete(ref: String?) {
        if (ref == null || !REF.matches(ref)) return
        file(ref).delete(); part(ref).delete()
    }

    /** Room for [size] more bytes, keeping a margin so the database never runs out of disk. */
    fun hasRoomFor(size: Long) = dir.usableSpace > size + MARGIN

    /** Bytes on disk of all attachments (encrypted), and the free space on that disk. */
    fun usedBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L
    fun freeBytes(): Long = dir.usableSpace
    fun totalBytes(): Long = dir.totalSpace

    /** Leftovers of transfers interrupted by a crash. */
    fun cleanPartials() { dir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() } }

    private fun file(ref: String) = File(dir, ref.also { require(REF.matches(it)) })
    private fun part(ref: String) = File(dir, "$ref.part".also { require(REF.matches(ref)) })

    private fun aead(key: ByteArray) = AesGcmHkdfStreaming(key, "HmacSha256", 32, SEGMENT, 0)

    companion object {
        private val REF = Regex("^[0-9a-f]{32}$")
        private const val SEGMENT = 1 shl 20
        private const val MARGIN = 200L * 1024 * 1024
    }
}

/** Counts bytes written, to enforce the declared size of an incoming file. */
internal class CountingOutput(out: OutputStream) : FilterOutputStream(out) {
    var count = 0L
        private set
    override fun write(b: Int) { out.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
}
