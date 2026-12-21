package app.kumo.desktop.media

import app.kumo.desktop.t

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * A program that handles untrusted data (the video decoder) runs here, never inside Kumo: if a
 * crafted video took control of it, it would find no chats, no keys and no network.
 *
 *  - Windows: an AppContainer (the sandbox of Store apps and of Edge/Chrome's renderers) with no
 *    capabilities: no access to the user's files, the registry outside its own, the network or
 *    other windows; in a Job Object that kills it with Kumo, allows no child processes, caps its
 *    memory and blocks the clipboard and the desktop. Its environment is empty (no user names or
 *    paths).
 *  - Linux: bubblewrap, with every namespace unshared (no network, no other processes), an empty
 *    filesystem holding only the decoder (static, needs nothing else), no capabilities.
 *  - elsewhere, or without bubblewrap: [unavailableReason] says why, and videos are only saved.
 *
 * The only channel is the process's stdin (the video, from Kumo) and stdout (frames or sound back).
 */
object Sandbox {
    private val os = System.getProperty("os.name").lowercase()
    private val windows = os.startsWith("windows")
    private val linux = os.contains("linux")

    /** Memory limit of a sandboxed process. */
    const val MEMORY_LIMIT = 1536L shl 20

    /** null when sandboxed programs can run here; else why not (shown to the user). */
    fun unavailableReason(): String? = when {
        windows -> null
        linux -> if (bwrap() == null) t("Per vedere i video su questo computer installa bubblewrap (pacchetto \"bubblewrap\").") else null
        else -> t("La riproduzione dei video non è ancora disponibile su questo sistema.")
    }

    interface Proc {
        val stdin: OutputStream
        val stdout: InputStream
        /** Last lines the program wrote on stderr (its error messages, never media). */
        fun errors(): String
        /** Exit code, or null if still running after [ms]. */
        fun waitFor(ms: Long): Int?
        fun kill()
    }

    /** [mitigations]: Windows process mitigations (Win32k off...); false only in tests running system tools. */
    fun start(exe: File, args: List<String>, mitigations: Boolean = true): Proc = when {
        windows -> WinSandbox.start(exe, args, mitigations)
        linux -> {
            val bw = bwrap() ?: throw IOException("bubblewrap missing")
            val cmd = listOf(
                bw, "--unshare-all", "--die-with-parent", "--new-session", "--clearenv", "--cap-drop", "ALL",
                "--ro-bind", exe.absolutePath, "/decoder", "--dev", "/dev", "--chdir", "/",
                "--", "/decoder",
            ) + args
            JavaProc(ProcessBuilder(cmd).start())
        }
        else -> throw IOException("no sandbox on this system")
    }

    private fun bwrap(): String? =
        listOf("/usr/bin/bwrap", "/bin/bwrap", "/usr/local/bin/bwrap").firstOrNull { File(it).canExecute() }

    private class JavaProc(private val p: Process) : Proc {
        private val err = ErrTail()
        init { Thread({ p.errorStream.use { err.drain(it) } }, "decoder-stderr").apply { isDaemon = true; start() } }
        override val stdin: OutputStream get() = p.outputStream
        override val stdout: InputStream get() = p.inputStream
        override fun errors() = err.text()
        override fun waitFor(ms: Long): Int? = if (p.waitFor(ms, TimeUnit.MILLISECONDS)) p.exitValue() else null
        override fun kill() { p.destroyForcibly() }
    }
}

/** Keeps the last 4 KB of a program's stderr. */
internal class ErrTail {
    private val sb = StringBuilder()
    fun drain(i: InputStream) {
        val b = ByteArray(1024)
        while (true) {
            val n = runCatching { i.read(b) }.getOrDefault(-1)
            if (n < 0) return
            synchronized(sb) { sb.append(String(b, 0, n, Charsets.UTF_8)); if (sb.length > 4096) sb.delete(0, sb.length - 4096) }
        }
    }
    fun text(): String = synchronized(sb) { sb.toString() }
}

/** AppContainer + Job Object launcher (see [Sandbox]). Windows 10 or later. */
internal object WinSandbox {
    private const val CONTAINER = "app.kumo.desktop.decoder"

    @Suppress("FunctionName")
    private interface Userenv : StdCallLibrary {
        fun CreateAppContainerProfile(name: WString, display: WString, desc: WString, caps: Pointer?, count: Int, sid: PointerByReference): Int
        fun DeriveAppContainerSidFromAppContainerName(name: WString, sid: PointerByReference): Int
    }

    @Suppress("FunctionName")
    private interface K32 : StdCallLibrary {
        /** [size]: SIZE_T* (8 bytes, x64 only). */
        fun InitializeProcThreadAttributeList(list: Pointer?, count: Int, flags: Int, size: LongByReference): Boolean
        fun CreateJobObjectW(sa: Pointer?, name: WString?): WinNT.HANDLE?
        fun AssignProcessToJobObject(job: WinNT.HANDLE, process: WinNT.HANDLE): Boolean
        fun TerminateJobObject(job: WinNT.HANDLE, code: Int): Boolean
        fun ResumeThread(thread: WinNT.HANDLE): Int
        fun UpdateProcThreadAttribute(list: Pointer, flags: Int, attribute: BaseTSD.ULONG_PTR, value: Pointer, size: BaseTSD.SIZE_T, prev: Pointer?, retSize: Pointer?): Boolean
        fun DeleteProcThreadAttributeList(list: Pointer)
        fun CreateProcessW(app: WString?, cmd: Pointer, pa: Pointer?, ta: Pointer?, inherit: Boolean, flags: Int,
                           env: Pointer?, cwd: WString?, si: StartupInfoEx, pi: WinBase.PROCESS_INFORMATION): Boolean
        fun SetInformationJobObject(job: WinNT.HANDLE, cls: Int, info: Pointer, len: Int): Boolean
    }

    @Structure.FieldOrder("StartupInfo", "lpAttributeList")
    class StartupInfoEx : Structure() {
        @JvmField var StartupInfo = WinBase.STARTUPINFO()
        @JvmField var lpAttributeList: Pointer? = null
    }

    @Structure.FieldOrder("AppContainerSid", "Capabilities", "CapabilityCount", "Reserved")
    class SecurityCapabilities : Structure() {
        @JvmField var AppContainerSid: Pointer? = null
        @JvmField var Capabilities: Pointer? = null
        @JvmField var CapabilityCount = 0
        @JvmField var Reserved = 0
    }

    private val userenv by lazy { Native.load("userenv", Userenv::class.java, W32APIOptions.DEFAULT_OPTIONS) }
    private val k32x by lazy { Native.load("kernel32", K32::class.java, W32APIOptions.DEFAULT_OPTIONS) }
    private val k32 get() = Kernel32.INSTANCE

    private const val ALREADY_EXISTS = 0x800700B7.toInt()
    private const val ATTR_HANDLE_LIST = 0x00020002L
    private const val ATTR_SECURITY_CAPABILITIES = 0x00020009L
    private const val ATTR_CHILD_PROCESS_POLICY = 0x0002000EL
    private const val ATTR_MITIGATION_POLICY = 0x00020007L

    /**
     * PROCESS_CREATION_MITIGATION_POLICY_* (ALWAYS_ON) for the decoder, as for Chrome's renderers:
     * DEP, SEHOP, forced ASLR, heap corruption = termination, strict handle checks, no Win32k
     * system calls (the decoder imports no GUI library: a whole class of kernel bugs is out of
     * reach), no extension points (no injected DLLs), no dynamic code, no DLLs from network
     * shares or with a low integrity label, System32 DLLs first.
     */
    private const val MITIGATIONS: Long =
        0x1L or (0x1L shl 2) or (0x1L shl 8) or (0x1L shl 12) or (0x1L shl 24) or (0x1L shl 28) or
        (0x1L shl 32) or (0x1L shl 36) or (0x1L shl 52) or (0x1L shl 56) or (0x1L shl 60)
    private const val EXTENDED_STARTUPINFO_PRESENT = 0x00080000
    private const val CREATE_SUSPENDED = 0x4
    /** No console at all (CREATE_NO_WINDOW would still start a conhost.exe, which the Job forbids). */
    private const val DETACHED_PROCESS = 0x8
    private const val CREATE_UNICODE_ENVIRONMENT = 0x400
    private const val STARTF_USESTDHANDLES = 0x100

    @Volatile private var sid: Pointer? = null
    private val granted = HashSet<String>()

    @Synchronized private fun containerSid(): Pointer {
        sid?.let { return it }
        val ref = PointerByReference()
        var hr = userenv.CreateAppContainerProfile(WString(CONTAINER), WString("Kumo decoder"), WString("Kumo: video decoder sandbox"), null, 0, ref)
        if (hr == ALREADY_EXISTS) hr = userenv.DeriveAppContainerSidFromAppContainerName(WString(CONTAINER), ref)
        if (hr != 0) throw IOException("AppContainer: 0x%08x".format(hr))
        return ref.value.also { sid = it }
    }

    /** The container may read and run [exe] (and nothing else of Kumo's). FAT drives have no ACLs: nothing to do. */
    @Synchronized private fun allow(exe: File, sidString: String) {
        if (!granted.add(exe.absolutePath)) return
        runCatching {
            val p = ProcessBuilder("icacls", exe.absolutePath, "/grant", "*$sidString:(RX)").redirectErrorStream(true).start()
            p.inputStream.readAllBytes()
            p.waitFor(20, TimeUnit.SECONDS)
        }
    }

    /** [mitigations] off only for the tests that run system programs (they need Win32k). */
    fun start(exe: File, args: List<String>, mitigations: Boolean = true): Sandbox.Proc {
        val sid = containerSid()
        val sidString = Advapi32Util.convertSidToStringSid(WinNT.PSID(sid))
        allow(exe, sidString)

        val sa = WinBase.SECURITY_ATTRIBUTES().apply { bInheritHandle = true; dwLength = WinDef.DWORD(size().toLong()) }
        fun pipe(): Pair<WinNT.HANDLE, WinNT.HANDLE> {
            val r = WinNT.HANDLEByReference(); val w = WinNT.HANDLEByReference()
            if (!k32.CreatePipe(r, w, sa, 1 shl 20)) throw IOException("CreatePipe ${k32.GetLastError()}")
            return r.value to w.value
        }
        val (inR, inW) = pipe()
        val (outR, outW) = pipe()
        val (errR, errW) = pipe()
        // Kumo's ends stay in Kumo.
        for (h in listOf(inW, outR, errR)) k32.SetHandleInformation(h, WinBase.HANDLE_FLAG_INHERIT, 0)
        val childEnds = listOf(inR, outW, errW)

        val job = k32x.CreateJobObjectW(null, null) ?: throw IOException("CreateJobObject")
        var attrList: Memory? = null
        var pi: WinBase.PROCESS_INFORMATION? = null
        try {
            limitJob(job)
            val sizeRef = LongByReference()
            k32x.InitializeProcThreadAttributeList(null, 4, 0, sizeRef)
            val list = Memory(sizeRef.value).also { attrList = it }
            if (!k32x.InitializeProcThreadAttributeList(list, 4, 0, sizeRef)) throw IOException("InitializeProcThreadAttributeList")
            val caps = SecurityCapabilities().apply { AppContainerSid = sid; write() }
            if (!k32x.UpdateProcThreadAttribute(list, 0, BaseTSD.ULONG_PTR(ATTR_SECURITY_CAPABILITIES), caps.pointer, BaseTSD.SIZE_T(caps.size().toLong()), null, null))
                throw IOException("security capabilities ${k32.GetLastError()}")
            // Only the three pipe ends are inherited, not every inheritable handle of Kumo.
            val handles = Memory(8L * childEnds.size).apply { childEnds.forEachIndexed { i, h -> setPointer(8L * i, h.pointer) } }
            if (!k32x.UpdateProcThreadAttribute(list, 0, BaseTSD.ULONG_PTR(ATTR_HANDLE_LIST), handles, BaseTSD.SIZE_T(handles.size()), null, null))
                throw IOException("handle list ${k32.GetLastError()}")
            val noChildren = Memory(4).apply { setInt(0, 1) } // PROCESS_CREATION_CHILD_PROCESS_RESTRICTED
            k32x.UpdateProcThreadAttribute(list, 0, BaseTSD.ULONG_PTR(ATTR_CHILD_PROCESS_POLICY), noChildren, BaseTSD.SIZE_T(4), null, null)
            if (mitigations) {
                val policy = Memory(8).apply { setLong(0, MITIGATIONS) }
                if (!k32x.UpdateProcThreadAttribute(list, 0, BaseTSD.ULONG_PTR(ATTR_MITIGATION_POLICY), policy, BaseTSD.SIZE_T(8), null, null))
                    throw IOException("mitigation policy ${k32.GetLastError()}")
            }

            val si = StartupInfoEx()
            si.StartupInfo.dwFlags = STARTF_USESTDHANDLES
            si.StartupInfo.hStdInput = inR
            si.StartupInfo.hStdOutput = outW
            si.StartupInfo.hStdError = errW
            si.lpAttributeList = list
            si.StartupInfo.cb = WinDef.DWORD(si.size().toLong())
            val cmdLine = (listOf(exe.absolutePath) + args).joinToString(" ", transform = ::quote)
            val cmd = Memory((cmdLine.length + 1) * 2L).apply { setWideString(0, cmdLine) }
            val root = System.getenv("SystemRoot") ?: "C:\\Windows"
            // No user name or path: Windows points the profile variables of an AppContainer at its
            // own folders, and fails (203) if they are missing, so they are given neutral values.
            val envText = listOf("APPDATA", "LOCALAPPDATA", "SystemRoot", "TEMP", "TMP", "USERPROFILE")
                .joinToString("") { "$it=$root\u0000" } + "\u0000"
            // Written char by char: the block is NUL-separated.
            val env = Memory(envText.length * 2L).apply { envText.forEachIndexed { i, c -> setChar(2L * i, c) } }
            pi = WinBase.PROCESS_INFORMATION()
            if (!k32x.CreateProcessW(WString(exe.absolutePath), cmd, null, null, true,
                    EXTENDED_STARTUPINFO_PRESENT or CREATE_SUSPENDED or DETACHED_PROCESS or CREATE_UNICODE_ENVIRONMENT,
                    env, WString(root), si, pi)) throw IOException("CreateProcess ${k32.GetLastError()}")
            if (!k32x.AssignProcessToJobObject(job, pi.hProcess)) {
                k32.TerminateProcess(pi.hProcess, 1)
                throw IOException("AssignProcessToJobObject ${k32.GetLastError()}")
            }
            k32x.ResumeThread(pi.hThread)
            k32.CloseHandle(pi.hThread)
        } catch (e: Throwable) {
            pi?.hProcess?.let { k32.CloseHandle(it) }
            k32.CloseHandle(job)
            (childEnds + listOf(inW, outR, errR)).forEach { k32.CloseHandle(it) }
            throw e
        } finally {
            attrList?.let { k32x.DeleteProcThreadAttributeList(it) }
        }
        childEnds.forEach { k32.CloseHandle(it) }
        return WinProc(pi.hProcess, job, inW, outR, errR)
    }

    private fun limitJob(job: WinNT.HANDLE) {
        // JOBOBJECT_EXTENDED_LIMIT_INFORMATION (x64 layout, 144 bytes).
        val ext = Memory(144).apply { clear() }
        val flags = 0x2000 /* KILL_ON_JOB_CLOSE */ or 0x8 /* ACTIVE_PROCESS */ or 0x100 /* PROCESS_MEMORY */ or
            0x400 /* DIE_ON_UNHANDLED_EXCEPTION */
        ext.setInt(16, flags)
        ext.setInt(40, 1) // ActiveProcessLimit
        ext.setLong(112, Sandbox.MEMORY_LIMIT) // ProcessMemoryLimit
        if (!k32x.SetInformationJobObject(job, 9, ext, 144)) throw IOException("job limits ${k32.GetLastError()}")
        // JOBOBJECT_BASIC_UI_RESTRICTIONS: desktop, display settings, exit windows, atoms, handles,
        // clipboard, system parameters (also covered by the Win32k lockdown; kept as a second wall).
        val ui = Memory(4).apply { setInt(0, 0xFF) }
        if (!k32x.SetInformationJobObject(job, 4, ui, 4)) throw IOException("job UI limits ${k32.GetLastError()}")
    }

    /** Windows command-line quoting (CommandLineToArgvW rules). */
    private fun quote(a: String): String {
        if (a.isNotEmpty() && a.none { it == ' ' || it == '\t' || it == '"' }) return a
        val sb = StringBuilder("\"")
        var slashes = 0
        for (c in a) {
            when (c) {
                '\\' -> slashes++
                '"' -> { sb.append("\\".repeat(slashes * 2 + 1)).append('"'); slashes = 0 }
                else -> { sb.append("\\".repeat(slashes)).append(c); slashes = 0 }
            }
        }
        sb.append("\\".repeat(slashes * 2)).append('"')
        return sb.toString()
    }

    private class WinProc(
        private val process: WinNT.HANDLE, private val job: WinNT.HANDLE,
        private val inW: WinNT.HANDLE, private val outR: WinNT.HANDLE, private val errR: WinNT.HANDLE,
    ) : Sandbox.Proc {
        private val k32 = Kernel32.INSTANCE
        private val err = ErrTail()
        @Volatile private var closed = false

        init { Thread({ err.drain(HandleInput(errR)) }, "decoder-stderr").apply { isDaemon = true; start() } }

        override val stdin: OutputStream = object : OutputStream() {
            private var open = true
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                var o = off
                var left = len
                val chunk = ByteArray(minOf(len, 64 shl 10).coerceAtLeast(1))
                while (left > 0) {
                    if (!open || closed) throw IOException("closed")
                    val n = minOf(left, chunk.size)
                    System.arraycopy(b, o, chunk, 0, n)
                    val wrote = IntByReference()
                    if (!k32.WriteFile(inW, chunk, n, wrote, null)) throw IOException("pipe closed")
                    o += wrote.value; left -= wrote.value
                }
            }
            @Synchronized override fun close() { if (open) { open = false; k32.CloseHandle(inW) } }
        }
        override val stdout: InputStream = HandleInput(outR)

        override fun errors() = err.text()

        override fun waitFor(ms: Long): Int? {
            if (k32.WaitForSingleObject(process, ms.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()) != WinBase.WAIT_OBJECT_0) return null
            val code = IntByReference()
            k32.GetExitCodeProcess(process, code)
            return code.value
        }

        @Synchronized override fun kill() {
            if (closed) return
            closed = true
            k32x.TerminateJobObject(job, 1)
            runCatching { stdin.close() }
            k32.CloseHandle(job)
            k32.CloseHandle(process)
        }
    }

    /** Reads a pipe handle; -1 when the other side closed it. */
    private class HandleInput(private val h: WinNT.HANDLE) : InputStream() {
        private val k32 = Kernel32.INSTANCE
        private var eof = false
        private var open = true
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (eof || len == 0) return if (eof) -1 else 0
            val tmp = if (off == 0) b else ByteArray(len)
            val got = IntByReference()
            if (!k32.ReadFile(h, tmp, len, got, null) || got.value == 0) { eof = true; return -1 }
            if (off != 0) System.arraycopy(tmp, 0, b, off, got.value)
            return got.value
        }
        @Synchronized override fun close() { if (open) { open = false; k32.CloseHandle(h) } }
    }
}
