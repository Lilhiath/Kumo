package app.kumo.desktop.tor

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions

/**
 * Windows' own answer to "which proxy for this address?": WinHTTP runs the proxy auto-config
 * script (PAC, with its JavaScript) and the automatic discovery (WPAD) exactly as Windows does,
 * which a text search in the script can't. Read only: nothing is changed in Windows' settings.
 */
internal object WinProxy {
    @Suppress("FunctionName")
    private interface WinHttp : StdCallLibrary {
        fun WinHttpOpen(agent: WString?, accessType: Int, proxy: WString?, bypass: WString?, flags: Int): Pointer?
        fun WinHttpCloseHandle(handle: Pointer): Boolean
        fun WinHttpSetTimeouts(handle: Pointer, resolve: Int, connect: Int, send: Int, receive: Int): Boolean
        fun WinHttpGetProxyForUrl(session: Pointer, url: WString, options: AutoProxyOptions, info: ProxyInfo): Boolean
        fun WinHttpGetIEProxyConfigForCurrentUser(config: IeProxyConfig): Boolean
    }

    @Suppress("FunctionName")
    private interface Kernel : StdCallLibrary {
        fun GlobalFree(mem: Pointer): Pointer?
    }

    @Structure.FieldOrder("dwFlags", "dwAutoDetectFlags", "lpszAutoConfigUrl", "lpvReserved", "dwReserved", "fAutoLogonIfChallenged")
    class AutoProxyOptions : Structure() {
        @JvmField var dwFlags = 0
        @JvmField var dwAutoDetectFlags = 0
        @JvmField var lpszAutoConfigUrl: WString? = null
        @JvmField var lpvReserved: Pointer? = null
        @JvmField var dwReserved = 0
        @JvmField var fAutoLogonIfChallenged = 0
    }

    @Structure.FieldOrder("dwAccessType", "lpszProxy", "lpszProxyBypass")
    class ProxyInfo : Structure() {
        @JvmField var dwAccessType = 0
        @JvmField var lpszProxy: Pointer? = null
        @JvmField var lpszProxyBypass: Pointer? = null
    }

    @Structure.FieldOrder("fAutoDetect", "lpszAutoConfigUrl", "lpszProxy", "lpszProxyBypass")
    class IeProxyConfig : Structure() {
        @JvmField var fAutoDetect = 0
        @JvmField var lpszAutoConfigUrl: Pointer? = null
        @JvmField var lpszProxy: Pointer? = null
        @JvmField var lpszProxyBypass: Pointer? = null
    }

    private val windows = System.getProperty("os.name").orEmpty().startsWith("Windows")
    private val winhttp by lazy { if (windows) runCatching { Native.load("winhttp", WinHttp::class.java, W32APIOptions.UNICODE_OPTIONS) }.getOrNull() else null }
    private val kernel by lazy { if (windows) runCatching { Native.load("kernel32", Kernel::class.java) }.getOrNull() else null }

    /** Windows' proxy settings of this user: automatic discovery, script, fixed proxy. */
    data class IeConfig(val autoDetect: Boolean, val pacUrl: String?, val proxy: String?)

    fun currentUser(): IeConfig? {
        val api = winhttp ?: return null
        val c = IeProxyConfig()
        if (!api.WinHttpGetIEProxyConfigForCurrentUser(c)) return null
        c.read()
        return IeConfig(c.fAutoDetect != 0, take(c.lpszAutoConfigUrl), take(c.lpszProxy)).also { take(c.lpszProxyBypass) }
    }

    /**
     * The proxy list ("host:port;host2:port" or with "https=" prefixes) the script [pacUrl] (or
     * the automatic discovery, if null) gives for [url]; "" = DIRECT; null = no answer.
     */
    fun proxyFor(url: String, pacUrl: String?): String? {
        val api = winhttp ?: return null
        val session = api.WinHttpOpen(WString("Mozilla/5.0"), ACCESS_NO_PROXY, null, null, 0) ?: return null
        try {
            api.WinHttpSetTimeouts(session, 5_000, 5_000, 5_000, 10_000)
            val opts = AutoProxyOptions().apply {
                if (pacUrl != null) { dwFlags = AUTOPROXY_CONFIG_URL; lpszAutoConfigUrl = WString(pacUrl) }
                else { dwFlags = AUTOPROXY_AUTO_DETECT; dwAutoDetectFlags = DETECT_DHCP or DETECT_DNS_A }
                // The script's server may ask for the Windows login, as for any intranet page.
                fAutoLogonIfChallenged = 1
            }
            val info = ProxyInfo()
            if (!api.WinHttpGetProxyForUrl(session, WString(url), opts, info)) return null
            info.read()
            val proxy = take(info.lpszProxy)
            take(info.lpszProxyBypass)
            return if (info.dwAccessType == ACCESS_NAMED_PROXY) proxy.orEmpty() else ""
        } finally {
            api.WinHttpCloseHandle(session)
        }
    }

    /** Copies a string WinHTTP allocated and frees it. */
    private fun take(p: Pointer?): String? {
        if (p == null) return null
        return try { p.getWideString(0) } finally { kernel?.GlobalFree(p) }
    }

    private const val ACCESS_NO_PROXY = 1
    private const val ACCESS_NAMED_PROXY = 3
    private const val AUTOPROXY_AUTO_DETECT = 1
    private const val AUTOPROXY_CONFIG_URL = 2
    private const val DETECT_DHCP = 1
    private const val DETECT_DNS_A = 2
}
