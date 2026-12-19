package app.kumo.desktop

import java.io.File

/**
 * Files that came from someone else and get saved on this computer (both modes: the desktop
 * account and the phone's chats in linked mode). One place for the three rules:
 *  - the name can't fool the user or the system (no bidi overrides like "invoice‮fdp.exe",
 *    no path parts, no trailing dots or spaces that Windows drops, no device names like CON);
 *  - programs and scripts get an explicit warning before they are saved;
 *  - on Windows the saved file carries the Mark of the Web (Zone.Identifier, ZoneId=3), so
 *    SmartScreen, Office Protected View and the other protections treat it as downloaded.
 */
object SafeFiles {
    private val WINDOWS = System.getProperty("os.name").startsWith("Windows")
    private const val MAX_NAME = 150

    /** A file name received from a contact, safe to show and to use as the default save name. */
    fun name(raw: String, fallback: String = "file"): String {
        var n = raw
            // Control and format characters (bidi overrides, zero-width ones) can disguise an extension.
            .filterNot { Character.getType(it).let { t -> t == Character.CONTROL.toInt() || t == Character.FORMAT.toInt() } }
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimStart('.')
            // Windows silently drops trailing dots and spaces: "a.exe." would become "a.exe".
            .trimEnd('.', ' ')
        if (n.length > MAX_NAME) {
            val ext = n.substringAfterLast('.', "").take(16)
            n = if (ext.isNotEmpty()) n.take(MAX_NAME - ext.length - 1).trimEnd('.', ' ') + "." + ext else n.take(MAX_NAME).trimEnd('.', ' ')
        }
        // CON, NUL, COM1, LPT1... (also with an extension) are devices on Windows, not files.
        if (RESERVED.matches(n.substringBefore('.'))) n = "_$n"
        return n.ifBlank { fallback }
    }

    /** Programs, scripts and documents with macros: saving them needs an explicit confirmation. */
    fun isRisky(name: String): Boolean =
        name.trimEnd('.', ' ').substringAfterLast('.', "").lowercase().trim() in RISKY

    /**
     * Marks [file] as downloaded from the Internet (Windows only; elsewhere nothing to do). Call it
     * on the temporary file before it gets its final name, so it is never there without the mark.
     */
    fun markDownloaded(file: File) {
        if (!WINDOWS) return
        runCatching { writeStream(file, "Zone.Identifier", "[ZoneTransfer]\r\nZoneId=3\r\n".toByteArray()) }
    }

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

    /** Reads an NTFS alternate data stream (null if missing or not on Windows); for checks and tests. */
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

    private val RESERVED = Regex("(?i)^(con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³])$")

    private val RISKY = setOf(
        // Windows programs, installers and scripts
        "exe", "com", "scr", "pif", "cpl", "dll", "ocx", "sys", "drv", "msi", "msp", "mst", "msix", "msixbundle",
        "appx", "appxbundle", "appinstaller", "application", "appref-ms", "gadget", "bat", "cmd", "ps1", "psm1",
        "psd1", "ps1xml", "psc1", "vbs", "vbe", "vb", "js", "jse", "ws", "wsf", "wsc", "wsh", "hta", "msc", "reg", "inf",
        "scf", "lnk", "url", "website", "settingcontent-ms", "library-ms", "search-ms", "searchconnector-ms",
        "diagcab", "chm", "hlp", "xll", "xlam", "ppam", "jar", "jnlp", "py", "pyw", "pyz", "pl", "rb", "lua",
        // Disk images and archives that mount or unpack without the Mark of the Web
        "iso", "img", "vhd", "vhdx", "udf",
        // Office documents with macros
        "docm", "dotm", "xlsm", "xltm", "xlsb", "pptm", "potm", "ppsm", "sldm",
        // Linux and macOS
        "sh", "bash", "zsh", "run", "bin", "desktop", "appimage", "deb", "rpm", "snap", "flatpakref",
        "app", "command", "tool", "pkg", "dmg", "workflow", "scpt",
    )
}
