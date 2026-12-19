package app.kumo.desktop.account

import app.kumo.desktop.peer.FileInfo
import app.kumo.desktop.peer.PeerStore
import app.kumo.desktop.peer.PeerWire
import org.apache.commons.imaging.Imaging
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Files of the desktop account: import for sending, safe decoding of photos, export on "Save...". */
object AccountFiles {

    /** Encrypts a file picked by the user into the store and queues its announcement. */
    /** [groups] given = [contactId] is a group chat: the file goes to its members, signed. */
    fun send(store: PeerStore, contactId: Long, source: File, groups: app.kumo.desktop.peer.GroupStore? = null) {
        val size = source.length()
        require(source.isFile && size in 0..PeerWire.MAX_FILE_SIZE) { "file too large" }
        import(store, contactId, PeerWire.fileName(source.name), groups) { source.inputStream() }
    }

    /** A voice note recorded here: from memory straight into the encrypted store (never a plain file). */
    fun sendVoice(store: PeerStore, contactId: Long, ogg: ByteArray, groups: app.kumo.desktop.peer.GroupStore? = null) {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(java.util.Date())
        import(store, contactId, "Vocale_$stamp.ogg", groups) { ogg.inputStream() }
    }

    private fun import(store: PeerStore, contactId: Long, name: String, groups: app.kumo.desktop.peer.GroupStore?, open: () -> java.io.InputStream) {
        val sealed = store.files.newSealed()
        val sha = MessageDigest.getInstance("SHA-256")
        try {
            var copied = 0L
            store.files.openOutput(sealed).use { out ->
                open().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        copied += n
                        if (copied > PeerWire.MAX_FILE_SIZE) throw IOException("file too large")
                        sha.update(buf, 0, n); out.write(buf, 0, n)
                    }
                }
            }
            store.files.commit(sealed.ref)
            if (groups != null) {
                if (!groups.sendFile(contactId, sealed.ref, sealed.key, name, PeerWire.mimeFor(name), copied, sha.digest())) throw IOException("not in the group")
            } else store.sendFile(contactId, sealed.ref, sealed.key, name, PeerWire.mimeFor(name), copied, sha.digest())
        } catch (e: Exception) {
            store.files.discard(sealed.ref); store.files.delete(sealed.ref)
            throw e
        }
    }

    /**
     * A received photo, decoded with Commons Imaging (pure Java: a malicious image can at most
     * throw, never corrupt memory). Size checked from the header before decoding (no
     * decompression bombs); the result is scaled down to [maxSide]. Null if not decodable.
     */
    fun decodePhoto(store: PeerStore, f: FileInfo, maxSide: Int): BufferedImage? {
        if (!f.available || f.mime !in DECODABLE || f.size > MAX_DECODE_BYTES) return null
        return runCatching {
            val bytes = store.files.openInput(f.ref!!, f.key!!).use { it.readNBytes(MAX_DECODE_BYTES.toInt() + 1) }
            if (bytes.size > MAX_DECODE_BYTES) return null
            val dim = Imaging.getImageSize(bytes)
            if (dim.width <= 0 || dim.height <= 0 || dim.width.toLong() * dim.height > MAX_PIXELS) return null
            val img = Imaging.getBufferedImage(bytes)
            scale(img, maxSide)
        }.getOrNull()
    }

    private fun scale(img: BufferedImage, maxSide: Int): BufferedImage {
        val s = minOf(1.0, maxSide.toDouble() / maxOf(img.width, img.height))
        val w = maxOf(1, (img.width * s).toInt()); val h = maxOf(1, (img.height * s).toInt())
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        out.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            drawImage(img, 0, 0, w, h, null)
            dispose()
        }
        return out
    }

    /** Programs and scripts: saving them gets an explicit warning. */
    fun isRisky(name: String) = name.substringAfterLast('.', "").lowercase() in RISKY

    /**
     * "Save...": decrypts to [target] (through a .part file, renamed only when complete and
     * authenticated). On Windows the file is marked as downloaded from the Internet (Mark of the
     * Web), so SmartScreen and Office open it with their protections.
     */
    fun export(store: PeerStore, f: FileInfo, target: File) {
        check(f.available)
        val part = File(target.parentFile, target.name + ".part")
        try {
            store.files.openInput(f.ref!!, f.key!!).use { input -> part.outputStream().use { input.copyTo(it) } }
            if (target.exists()) target.delete()
            check(part.renameTo(target)) { "not saved" }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
        if (WINDOWS) runCatching { writeStream(target, "Zone.Identifier", "[ZoneTransfer]\r\nZoneId=3\r\n".toByteArray()) }
    }

    private val WINDOWS = System.getProperty("os.name").startsWith("Windows")

    /** NTFS alternate data stream (java.io refuses ':' in paths): through the Win32 API. */
    private fun writeStream(file: File, stream: String, data: ByteArray) {
        val k = com.sun.jna.platform.win32.Kernel32.INSTANCE
        val h = k.CreateFile(
            file.absolutePath + ":" + stream, com.sun.jna.platform.win32.WinNT.GENERIC_WRITE, 0, null,
            com.sun.jna.platform.win32.WinNT.CREATE_ALWAYS, com.sun.jna.platform.win32.WinNT.FILE_ATTRIBUTE_NORMAL, null,
        )
        check(h != com.sun.jna.platform.win32.WinBase.INVALID_HANDLE_VALUE) { "stream not created" }
        try {
            val written = com.sun.jna.ptr.IntByReference()
            check(k.WriteFile(h, data, data.size, written, null) && written.value == data.size)
        } finally {
            k.CloseHandle(h)
        }
    }

    /** Reads an NTFS alternate data stream (null if missing); for checks and tests. */
    internal fun readStream(file: File, stream: String): String? {
        if (!WINDOWS) return null
        val k = com.sun.jna.platform.win32.Kernel32.INSTANCE
        val h = k.CreateFile(
            file.absolutePath + ":" + stream, com.sun.jna.platform.win32.WinNT.GENERIC_READ, 0, null,
            com.sun.jna.platform.win32.WinNT.OPEN_EXISTING, com.sun.jna.platform.win32.WinNT.FILE_ATTRIBUTE_NORMAL, null,
        )
        if (h == com.sun.jna.platform.win32.WinBase.INVALID_HANDLE_VALUE) return null
        try {
            val buf = ByteArray(4096); val read = com.sun.jna.ptr.IntByReference()
            k.ReadFile(h, buf, buf.size, read, null)
            return String(buf, 0, read.value)
        } finally {
            k.CloseHandle(h)
        }
    }

    private val DECODABLE = setOf("image/jpeg", "image/png", "image/gif", "image/bmp")
    private const val MAX_DECODE_BYTES = 16L * 1024 * 1024
    private const val MAX_PIXELS = 50_000_000L
    private val RISKY = setOf(
        "exe", "msi", "bat", "cmd", "com", "scr", "pif", "ps1", "psm1", "vbs", "vbe", "js", "jse", "wsf", "wsh", "hta",
        "lnk", "jar", "dll", "cpl", "reg", "inf", "msc", "application", "appref-ms", "iso", "img", "vhd", "vhdx",
        "sh", "app", "command", "pkg", "dmg", "deb", "rpm", "appimage", "docm", "xlsm", "pptm",
    )
}
