package app.kumo.desktop.tor

import app.kumo.desktop.SecretVault
import app.kumo.desktop.t
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A proxy in front of Tor, for networks (offices, schools) where the only way out is the
 * organisation's proxy. Tor itself connects through it (HTTPSProxy / Socks4Proxy / Socks5Proxy)
 * and hands it to lyrebird (TOR_PT_PROXY), so meek, WebTunnel and obfs4 bridges go through it too.
 * Everything is still inside Tor: the proxy only sees an encrypted connection to a Tor relay or
 * bridge, never what Kumo sends or to whom.
 *
 * Settings are given to Tor over the control port only (never in the torrc file). The server is a
 * plain file (the network sees it anyway); a user name and password are sealed in the vault.
 */
enum class ProxyMode { OFF, SYSTEM, MANUAL, PAC }

enum class ProxyType { HTTP, SOCKS5, SOCKS4 }

data class ProxyServer(val type: ProxyType, val host: String, val port: Int) {
    /** host:port as Tor wants it (IPv6 in brackets). */
    val address: String get() = (if (':' in host) "[$host]" else host) + ":" + port
}

sealed interface ProxyPlan {
    data object None : ProxyPlan
    data class Use(val server: ProxyServer, val user: String? = null, val password: String? = null) : ProxyPlan
    data class Blocked(val reason: String) : ProxyPlan
}

object Proxies {
    private val HOST = Regex("""[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?)*""")
    private val IPV6 = Regex("""[0-9A-Fa-f:.]{2,45}""")

    /** A host name, an IPv4 address or an IPv6 address (with or without brackets); null = not valid. */
    fun host(text: String): String? {
        val h = text.trim().removePrefix("[").removeSuffix("]")
        return when {
            h.isEmpty() || h.length > 253 -> null
            ':' in h -> h.takeIf { IPV6.matches(it) && it.count { c -> c == ':' } >= 2 }
            HOST.matches(h) -> h
            else -> null
        }
    }

    fun port(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    /** A user name or password Tor can take: printable ASCII, at most 255 characters. */
    fun credential(text: String): Boolean = text.length in 1..255 && text.all { it.code in 0x20..0x7E }

    /** "host:port", "[v6]:port" or a URL like http://host:port/ (scheme sets the type). */
    fun parseServer(text: String, default: ProxyType = ProxyType.HTTP): ProxyServer? {
        var s = text.trim()
        var type = default
        val scheme = s.substringBefore("://", "").lowercase()
        if (scheme.isNotEmpty()) {
            type = when (scheme) {
                "http", "https" -> ProxyType.HTTP
                "socks5", "socks5h", "socks" -> ProxyType.SOCKS5
                "socks4", "socks4a" -> ProxyType.SOCKS4
                else -> return null
            }
            s = s.substringAfter("://").substringBefore('/').substringAfterLast('@')
        }
        val sep = s.lastIndexOf(':')
        if (sep <= 0) return null
        val host = host(s.substring(0, sep)) ?: return null
        val port = port(s.substring(sep + 1)) ?: return null
        return ProxyServer(type, host, port)
    }

    /**
     * Windows' "ProxyServer" value: "host:port" (the same proxy for everything) or
     * "http=h:p;https=h:p;socks=h:p". HTTPS first (what Tor needs: CONNECT), then HTTP, then SOCKS
     * (SOCKS 4 in Windows' settings).
     */
    fun parseWindows(value: String): ProxyServer? {
        val v = value.trim()
        // A list from a script or WinHTTP ("a:8080;b:8080" or "PROXY a:8080; DIRECT"): the first one.
        if ('=' !in v) return v.split(';', ' ').map { it.trim() }.filter { it.isNotEmpty() && it.uppercase() != "PROXY" }
            .firstNotNullOfOrNull { parseServer(it) }
        val parts = v.split(';').mapNotNull { p ->
            val k = p.substringBefore('=').trim().lowercase()
            val server = p.substringAfter('=', "").trim()
            if (server.isEmpty()) null else k to server
        }.toMap()
        parts["https"]?.let { parseServer(it) }?.let { return it }
        parts["http"]?.let { parseServer(it) }?.let { return it }
        return parts["socks"]?.let { parseServer(it, ProxyType.SOCKS4) }
    }

    /** The first "PROXY host:port" of a proxy auto-config script (no JavaScript is run). */
    fun parsePac(script: String): ProxyServer? =
        Regex("""\b(PROXY|HTTPS|SOCKS5|SOCKS)\s+([A-Za-z0-9.\-\[\]:]+:\d{1,5})""").find(script)?.let { m ->
            val type = when (m.groupValues[1]) { "SOCKS5" -> ProxyType.SOCKS5; "SOCKS" -> ProxyType.SOCKS4; else -> ProxyType.HTTP }
            parseServer(m.groupValues[2], type)
        }

    /** What the computer uses: Windows' proxy settings, or the usual variables elsewhere. */
    data class Detected(val server: ProxyServer?, val pacUrl: String?)

    /** The address the proxy is asked for (Tor relays and bridges are reached like a website on 443). */
    private const val PROBE_URL = "https://www.torproject.org/"

    /**
     * A script address as typed ("proxy2.example.it/proxy.pac" or with http://); null = not one.
     * Only http, https and file.
     */
    fun pacUrl(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2000 || t.any { it.code !in 0x21..0x7E }) return null
        val withScheme = if ("://" in t) t else "http://$t"
        val u = runCatching { java.net.URI(withScheme) }.getOrNull() ?: return null
        return when (u.scheme?.lowercase()) {
            "http", "https" -> withScheme.takeIf { u.host?.let(::host) != null }
            "file" -> withScheme
            else -> null
        }
    }

    /**
     * The proxy the script at [url] gives for Tor's connections: run by Windows itself (WinHTTP)
     * where possible, otherwise the first PROXY entry of the script. [Result.success] with null =
     * the script says DIRECT; failure = the script could not be read.
     */
    fun fromScript(url: String): Result<ProxyServer?> {
        WinProxy.proxyFor(PROBE_URL, url)?.let { list -> return Result.success(if (list.isEmpty()) null else parseWindows(list)) }
        val text = fetchPac(url) ?: return Result.failure(java.io.IOException("PAC not readable"))
        return Result.success(parsePac(text))
    }

    fun detect(): Detected {
        WinProxy.currentUser()?.let { ie ->
            // As Windows does: script first, then automatic discovery, then the fixed proxy.
            ie.pacUrl?.let { pac -> fromScript(pac).getOrNull()?.let { return Detected(it, pac) } }
            if (ie.autoDetect) WinProxy.proxyFor(PROBE_URL, null)?.takeIf { it.isNotEmpty() }?.let(::parseWindows)?.let { return Detected(it, ie.pacUrl) }
            return Detected(ie.proxy?.let(::parseWindows), ie.pacUrl)
        }
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) {
            val key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"
            val enabled = reg(key, "ProxyEnable")?.let { it.removePrefix("0x").toIntOrNull(16) == 1 } == true
            val server = if (enabled) reg(key, "ProxyServer")?.let(::parseWindows) else null
            val pac = reg(key, "AutoConfigURL")?.takeIf { it.isNotBlank() }
            return Detected(server ?: pac?.let(::fromPac), pac)
        }
        val env = listOf("https_proxy", "HTTPS_PROXY", "http_proxy", "HTTP_PROXY", "all_proxy", "ALL_PROXY")
            .firstNotNullOfOrNull { System.getenv(it)?.takeIf { v -> v.isNotBlank() } }
        return Detected(env?.let { parseServer(if ("://" in it) it else "http://$it") }, null)
    }

    /**
     * The proxy named in the organisation's auto-config script. The script is read from where
     * Windows reads it (normally a server of the organisation), directly: Tor isn't running yet,
     * and nothing about Kumo is in the request.
     */
    private fun fromPac(url: String): ProxyServer? = fetchPac(url)?.let(::parsePac)

    private fun fetchPac(url: String): String? = runCatching {
        val u = java.net.URI(url)
        val text = when (u.scheme?.lowercase()) {
            "http", "https" -> {
                val c = u.toURL().openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
                c.connectTimeout = 5_000; c.readTimeout = 5_000; c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", "Mozilla/5.0")
                try {
                    if (c.responseCode != 200) return@runCatching null
                    c.inputStream.use { String(it.readNBytes(512 * 1024), Charsets.ISO_8859_1) }
                } finally { c.disconnect() }
            }
            "file" -> File(u).takeIf { it.isFile && it.length() < 512 * 1024 }?.readText(Charsets.ISO_8859_1)
            else -> null
        }
        text
    }.getOrNull()

    /** One value under an HKCU key through reg.exe (read only), null if missing. */
    private fun reg(key: String, name: String): String? = runCatching {
        val reg = File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32\\reg.exe")
        val p = ProcessBuilder(reg.absolutePath, "query", key, "/v", name).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(5, TimeUnit.SECONDS) || p.exitValue() != 0) return@runCatching null
        parseReg(out, name)
    }.getOrNull()

    internal fun parseReg(out: String, name: String): String? = out.lineSequence().map { it.trim() }
        .firstOrNull { it.startsWith("$name ") }
        ?.let { Regex("""^\S+\s+REG_\w+\s*(.*)$""").find(it)?.groupValues?.get(1)?.trim() }

    /** Tor options for [plan] (none without a proxy); [direct] = no bridges. */
    fun torOptions(plan: ProxyPlan, direct: Boolean): List<String> {
        if (plan !is ProxyPlan.Use) return emptyList()
        val s = plan.server
        val user = plan.user?.takeIf(::credential)
        val pass = plan.password?.takeIf(::credential)
        return buildList {
            when (s.type) {
                ProxyType.HTTP -> {
                    add("HTTPSProxy ${s.address}")
                    if (user != null && ':' !in user) add("HTTPSProxyAuthenticator $user:${pass.orEmpty()}")
                }
                ProxyType.SOCKS5 -> {
                    add("Socks5Proxy ${s.address}")
                    if (user != null && pass != null) { add("Socks5ProxyUsername $user"); add("Socks5ProxyPassword $pass") }
                }
                ProxyType.SOCKS4 -> add("Socks4Proxy ${s.address}")
            }
            // An organisation's web proxy usually lets out only port 443 (HTTPS): Tor then picks
            // only relays it can reach. Not with bridges, whose addresses are what they are.
            if (direct && s.type == ProxyType.HTTP) add("ReachableAddresses *:443")
        }
    }
}

/** The proxy choice of this computer (see [ProxyPlan]); read before every start of Tor. */
class ProxySettings(private val dir: File, private val vault: () -> SecretVault) {
    private val file get() = File(dir, "proxy.conf")

    /** [pacUrl]: the script of the PAC mode. */
    data class Saved(val mode: ProxyMode, val server: ProxyServer?, val pacUrl: String? = null)

    fun saved(): Saved {
        val map = runCatching { file.readLines() }.getOrDefault(emptyList())
            .mapNotNull { l -> l.substringBefore('=', "").takeIf { it.isNotEmpty() }?.let { it to l.substringAfter('=') } }.toMap()
        val mode = runCatching { ProxyMode.valueOf(map["mode"].orEmpty()) }.getOrDefault(ProxyMode.OFF)
        val type = runCatching { ProxyType.valueOf(map["type"].orEmpty()) }.getOrDefault(ProxyType.HTTP)
        val host = map["host"]?.let(Proxies::host)
        val port = map["port"]?.let(Proxies::port)
        return Saved(mode, if (host != null && port != null) ProxyServer(type, host, port) else null, map["pac"]?.let(Proxies::pacUrl))
    }

    val mode: ProxyMode get() = saved().mode

    /** User name and password ("" each when none; null = sealed but not readable now: vault locked). */
    fun credentials(): Pair<String, String>? {
        if (!File(dir, AUTH).exists()) return "" to ""
        val raw = runCatching { vault().read(AUTH) }.getOrNull()?.toString(Charsets.UTF_8) ?: return null
        return raw.substringBefore('\n') to raw.substringAfter('\n', "")
    }

    /** [credentials] null = leave the sealed ones as they are. */
    fun save(mode: ProxyMode, server: ProxyServer?, credentials: Pair<String, String>?, pacUrl: String? = null) {
        when {
            credentials == null -> Unit
            credentials.first.isNotEmpty() -> vault().write(AUTH, (credentials.first + "\n" + credentials.second).toByteArray())
            else -> vault().delete(AUTH)
        }
        dir.mkdirs()
        val text = buildString {
            append("mode=").append(mode.name).append('\n')
            server?.let { append("type=").append(it.type.name).append("\nhost=").append(it.host).append("\nport=").append(it.port).append('\n') }
            pacUrl?.let(Proxies::pacUrl)?.let { append("pac=").append(it).append('\n') }
        }
        val tmp = File(dir, "proxy.conf.tmp")
        tmp.writeText(text)
        SecretVault.ownerOnly(tmp)
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    /** What Tor must use now. A chosen proxy that can't be used keeps Tor off (never around it). */
    fun plan(
        script: (String) -> Result<ProxyServer?> = Proxies::fromScript,
        detect: () -> Proxies.Detected = Proxies::detect,
    ): ProxyPlan {
        val s = saved()
        if (s.mode == ProxyMode.OFF) return ProxyPlan.None
        val creds = credentials() ?: return ProxyPlan.Blocked(t("Sblocca Kumo per usare il proxy"))
        val server = when (s.mode) {
            ProxyMode.MANUAL -> s.server ?: return ProxyPlan.Blocked(t("Proxy non valido: controlla indirizzo e porta"))
            // The script says which proxy (or DIRECT); one that can't be read keeps Tor off.
            ProxyMode.PAC -> {
                val pac = s.pacUrl ?: return ProxyPlan.Blocked(t("Proxy non valido: controlla indirizzo e porta"))
                script(pac).getOrElse { return ProxyPlan.Blocked(t("Lo script del proxy non si apre: controlla l'indirizzo")) }
                    ?: return ProxyPlan.None
            }
            // The computer has no proxy now (e.g. a laptop at home): as the computer does, direct.
            ProxyMode.SYSTEM -> detect().server ?: return ProxyPlan.None
            ProxyMode.OFF -> return ProxyPlan.None
        }
        return ProxyPlan.Use(server, creds.first.ifEmpty { null }, creds.second.ifEmpty { null })
    }

    private companion object {
        const val AUTH = "proxy.auth"
    }
}
