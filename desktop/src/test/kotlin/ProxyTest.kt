import app.kumo.desktop.KeyGuard
import app.kumo.desktop.SecretVault
import app.kumo.desktop.tor.BridgeMode
import app.kumo.desktop.tor.BridgePlan
import app.kumo.desktop.tor.BridgeSettings
import app.kumo.desktop.tor.Bridges
import app.kumo.desktop.tor.Proxies
import app.kumo.desktop.tor.ProxyMode
import app.kumo.desktop.tor.ProxyPlan
import app.kumo.desktop.tor.ProxyServer
import app.kumo.desktop.tor.ProxyType
import app.kumo.desktop.tor.TorRuntime
import app.kumo.desktop.tor.TorState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class ProxyTest {
    private class MemoryGuard : KeyGuard {
        var key: ByteArray? = null
        override fun load() = key
        override fun store(key: ByteArray) { this.key = key }
        override fun delete() { key = null }
        override val label = "test"
    }

    @Test
    fun `server addresses - host names, IPv4, IPv6, URLs, nothing else`() {
        assertEquals(ProxyServer(ProxyType.HTTP, "proxy.example.com", 8080), Proxies.parseServer("proxy.example.com:8080"))
        assertEquals(ProxyServer(ProxyType.HTTP, "10.0.0.1", 3128), Proxies.parseServer("http://user@10.0.0.1:3128/"))
        assertEquals(ProxyServer(ProxyType.SOCKS5, "2001:db8::1", 1080), Proxies.parseServer("socks5://[2001:db8::1]:1080"))
        assertEquals("[2001:db8::1]:1080", Proxies.parseServer("socks5://[2001:db8::1]:1080")!!.address)
        assertNull(Proxies.parseServer("proxy.example.com"))
        assertNull(Proxies.parseServer("proxy.example.com:99999"))
        assertNull(Proxies.parseServer("ftp://proxy:21"))
        assertNull(Proxies.parseServer("evil host:80"))
        assertNull(Proxies.parseServer("a\"b:80"))
        assertNull(Proxies.host("-bad.example"))
        assertNull(Proxies.host("x\nSocksPort 9050"))
    }

    @Test
    fun `Windows settings - one proxy, per-protocol lists, PAC scripts, reg output`() {
        assertEquals(ProxyServer(ProxyType.HTTP, "proxy", 8080), Proxies.parseWindows("proxy:8080"))
        assertEquals(ProxyServer(ProxyType.HTTP, "secure", 8443), Proxies.parseWindows("http=web:80;https=secure:8443;socks=s:1080"))
        assertEquals(ProxyServer(ProxyType.HTTP, "web", 80), Proxies.parseWindows("http=web:80;ftp=f:21"))
        assertEquals(ProxyServer(ProxyType.SOCKS4, "s", 1080), Proxies.parseWindows("socks=s:1080"))
        val pac = """function FindProxyForURL(url, host) { if (isPlainHostName(host)) return "DIRECT"; return "PROXY wpad.corp.local:8080; DIRECT"; }"""
        assertEquals(ProxyServer(ProxyType.HTTP, "wpad.corp.local", 8080), Proxies.parsePac(pac))
        assertNull(Proxies.parsePac("""function FindProxyForURL(u, h) { return "DIRECT"; }"""))
        val reg = "\r\nHKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings\r\n    ProxyEnable    REG_DWORD    0x1\r\n    ProxyServer    REG_SZ    proxy:8080\r\n"
        assertEquals("0x1", Proxies.parseReg(reg, "ProxyEnable"))
        assertEquals("proxy:8080", Proxies.parseReg(reg, "ProxyServer"))
        assertNull(Proxies.parseReg(reg, "AutoConfigURL"))
    }

    @Test
    fun `Tor options - per type, credentials, port 443 only without bridges`() {
        val http = ProxyServer(ProxyType.HTTP, "proxy", 8080)
        assertEquals(listOf("HTTPSProxy proxy:8080", "ReachableAddresses *:443"), Proxies.torOptions(ProxyPlan.Use(http), direct = true))
        assertEquals(listOf("HTTPSProxy proxy:8080", "HTTPSProxyAuthenticator mario:pa ss"), Proxies.torOptions(ProxyPlan.Use(http, "mario", "pa ss"), direct = false))
        val socks = ProxyServer(ProxyType.SOCKS5, "10.0.0.1", 1080)
        assertEquals(listOf("Socks5Proxy 10.0.0.1:1080", "Socks5ProxyUsername u", "Socks5ProxyPassword p"), Proxies.torOptions(ProxyPlan.Use(socks, "u", "p"), direct = true))
        assertEquals(listOf("Socks4Proxy s:1080"), Proxies.torOptions(ProxyPlan.Use(ProxyServer(ProxyType.SOCKS4, "s", 1080), "u", "p"), direct = false))
        // A user name with a colon or a control character can't reach Tor.
        assertEquals(listOf("HTTPSProxy proxy:8080"), Proxies.torOptions(ProxyPlan.Use(http, "a:b", "p"), direct = false))
        assertEquals(listOf("HTTPSProxy proxy:8080"), Proxies.torOptions(ProxyPlan.Use(http, "a\nSocksPort 1", "p"), direct = false))
        assertTrue(Proxies.torOptions(ProxyPlan.None, direct = true).isEmpty())
    }

    @Test
    fun `settings - server in clear, credentials sealed, system proxy, never around a chosen proxy`() {
        val dir = TestDirs.create("kumo-proxy")
        val vault = SecretVault(dir, MemoryGuard())
        val b = BridgeSettings(dir) { vault }
        assertEquals(ProxyPlan.None, b.proxy.plan { error("not asked") })
        val server = ProxyServer(ProxyType.HTTP, "proxy.corp", 3128)
        b.proxy.save(ProxyMode.MANUAL, server, "mario" to "segreta-123")
        assertEquals(ProxyPlan.Use(server, "mario", "segreta-123"), b.proxy.plan())
        assertTrue(File(dir, "proxy.conf").readText().contains("proxy.corp"))
        assertTrue(dir.walkTopDown().filter { it.isFile }.none { String(it.readBytes(), Charsets.ISO_8859_1).contains("segreta-123") })
        // System proxy: what Windows uses now; none now = direct, as the computer does.
        b.proxy.save(ProxyMode.SYSTEM, server, null)
        val found = ProxyServer(ProxyType.HTTP, "wpad", 8080)
        assertEquals(ProxyPlan.Use(found, "mario", "segreta-123"), b.proxy.plan { Proxies.Detected(found, null) })
        assertEquals(ProxyPlan.None, b.proxy.plan { Proxies.Detected(null, null) })
        b.proxy.save(ProxyMode.OFF, null, "" to "")
        assertEquals("" to "", b.proxy.credentials())
        // A manual proxy whose file lost its server: Tor stays off.
        File(dir, "proxy.conf").writeText("mode=MANUAL\nhost=bad host\nport=1\n")
        assertTrue(b.proxy.plan() is ProxyPlan.Blocked)
    }

    @Test
    fun `PAC script - addresses with a path, saved, Tor follows what it says`() {
        assertEquals("http://proxy2.pippo.it/proxy4.pac", Proxies.pacUrl("proxy2.pippo.it/proxy4.pac"))
        assertEquals("https://wpad.corp/x.pac", Proxies.pacUrl(" https://wpad.corp/x.pac "))
        assertEquals("file:///C:/pac/proxy.pac", Proxies.pacUrl("file:///C:/pac/proxy.pac"))
        assertNull(Proxies.pacUrl("ftp://wpad/x.pac"))
        assertNull(Proxies.pacUrl("proxy pippo/x.pac"))
        assertNull(Proxies.pacUrl("wpad/x.pac\nmode=OFF"))
        // Windows answers with lists: the first usable entry wins.
        assertEquals(ProxyServer(ProxyType.HTTP, "a", 8080), Proxies.parseWindows("a:8080;b:8080"))
        assertEquals(ProxyServer(ProxyType.HTTP, "a", 8080), Proxies.parseWindows("PROXY a:8080; DIRECT"))

        val dir = TestDirs.create("kumo-pac")
        val vault = SecretVault(dir, MemoryGuard())
        val b = BridgeSettings(dir) { vault }
        b.proxy.save(ProxyMode.PAC, null, "" to "", "proxy2.pippo.it/proxy4.pac")
        assertEquals("http://proxy2.pippo.it/proxy4.pac", b.proxy.saved().pacUrl)
        val found = ProxyServer(ProxyType.HTTP, "proxy4", 8080)
        var asked: String? = null
        assertEquals(ProxyPlan.Use(found), b.proxy.plan(script = { asked = it; Result.success(found) }) { error("not asked") })
        assertEquals("http://proxy2.pippo.it/proxy4.pac", asked)
        assertEquals("DIRECT", ProxyPlan.None, b.proxy.plan(script = { Result.success(null) }) { error("not asked") })
        assertTrue("unreadable script keeps Tor off", b.proxy.plan(script = { Result.failure(java.io.IOException()) }) { error("not asked") } is ProxyPlan.Blocked)
    }

    @Test
    fun `PAC script served over HTTP - evaluated as Windows does`() {
        val pac = """function FindProxyForURL(url, host) { if (shExpMatch(host, "*.torproject.org")) return "PROXY proxy4.pippo.it:3128; DIRECT"; return "DIRECT"; }"""
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/proxy4.pac") { ex ->
            val body = pac.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/x-ns-proxy-autoconfig")
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val url = Proxies.pacUrl("127.0.0.1:${server.address.port}/proxy4.pac")!!
            assertEquals(ProxyServer(ProxyType.HTTP, "proxy4.pippo.it", 3128), Proxies.fromScript(url).getOrThrow())
            assertTrue(Proxies.fromScript("http://127.0.0.1:${server.address.port}/missing.pac").let { it.isFailure || it.getOrNull() == null })
        } finally { server.stop(0) }
    }

    @Test
    fun `WebTunnel and meek modes`() {
        val dir = TestDirs.create("kumo-webtunnel")
        val vault = SecretVault(dir, MemoryGuard())
        val b = BridgeSettings(dir) { vault }
        b.save(BridgeMode.MEEK, null)
        assertEquals(BridgePlan.Use(Bridges.BUILTIN_MEEK), b.plan())
        val wt = "webtunnel [2001:db8:1234::1]:443 0123456789ABCDEF0123456789ABCDEF01234567 url=https://example.org/abc ver=0.0.1"
        b.save(BridgeMode.WEBTUNNEL, "Bridge $wt\n${Bridges.BUILTIN_OBFS4[0]}")
        assertEquals("only WebTunnel lines", BridgePlan.Use(listOf(wt)), b.plan())
        assertEquals("custom lines untouched", "", b.customText())
        b.save(BridgeMode.WEBTUNNEL, Bridges.BUILTIN_OBFS4[0])
        assertTrue(b.plan() is BridgePlan.Blocked)
    }

    /**
     * A minimal HTTP CONNECT proxy like an office's: only port 443 (unless [anyPort]), optional
     * Basic authentication, every target recorded.
     */
    private class ConnectProxy(val auth: String? = null, val anyPort: Boolean = false) : AutoCloseable {
        val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        val targets = CopyOnWriteArrayList<String>()
        val refused = CopyOnWriteArrayList<String>()
        val port get() = server.localPort

        init {
            Thread({
                while (!server.isClosed) {
                    val c = runCatching { server.accept() }.getOrNull() ?: break
                    Thread({ handle(c) }, "proxy-conn").apply { isDaemon = true }.start()
                }
            }, "proxy").apply { isDaemon = true }.start()
        }

        private fun line(input: InputStream): String {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0 || b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar())
            }
        }

        private fun handle(c: Socket) = runCatching {
            c.use {
                val input = c.getInputStream()
                val out = c.getOutputStream()
                val request = line(input)
                val headers = generateSequence { line(input).takeIf { it.isNotEmpty() } }.toList()
                val target = request.split(' ').getOrNull(1).orEmpty()
                val okAuth = auth == null || headers.any {
                    it.startsWith("Proxy-Authorization:", true) &&
                        it.substringAfter(':').trim() == "Basic " + Base64.getEncoder().encodeToString(auth.toByteArray())
                }
                val port = target.substringAfterLast(':').toIntOrNull()
                if (!request.startsWith("CONNECT ") || port == null || (!anyPort && port != 443) || !okAuth) {
                    refused += target
                    out.write((if (!okAuth) "HTTP/1.1 407 Proxy Authentication Required\r\n\r\n" else "HTTP/1.1 403 Forbidden\r\n\r\n").toByteArray())
                    return@use
                }
                targets += target
                val host = target.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
                Socket().use { up ->
                    up.connect(InetSocketAddress(host, port), 15_000)
                    out.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); out.flush()
                    val t = Thread { pipe(up.getInputStream(), out) }.apply { isDaemon = true; start() }
                    pipe(input, up.getOutputStream())
                    t.join()
                }
            }
        }

        private fun pipe(i: InputStream, o: OutputStream) = runCatching {
            val buf = ByteArray(16_384)
            while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); o.flush() }
        }.also { runCatching { o.close() } }

        override fun close() = server.close()
    }

    /**
     * Real Tor through a local proxy that lets out only port 443, opt-in
     * (KUMO_PROXY_TEST=direct|meek|obfs4, minutes): with a user name and password, Tor must
     * bootstrap with every connection through the proxy.
     */
    @Test
    fun `real Tor bootstraps through an office-like proxy`() = runBlocking {
        val which = System.getenv("KUMO_PROXY_TEST")
        assumeTrue(which != null)
        ConnectProxy(auth = "mario:p@ss w/rd%:").use { proxy ->
            val dir = TestDirs.create("kumo-proxy-tor")
            val bridges = when (which) {
                "meek" -> BridgePlan.Use(Bridges.BUILTIN_MEEK)
                "obfs4" -> BridgePlan.Use(Bridges.BUILTIN_OBFS4)
                else -> BridgePlan.Direct
            }
            val server = ProxyServer(ProxyType.HTTP, "127.0.0.1", proxy.port)
            val tor = TorRuntime(dir, { bridges }, { ProxyPlan.Use(server, "mario", "p@ss w/rd%:") })
            try {
                val started = System.currentTimeMillis()
                val seconds = System.getenv("KUMO_PROXY_TIMEOUT_S")?.toLongOrNull() ?: 300
                runCatching { withTimeout(seconds * 1000) { tor.start() } }
                val s = tor.state.value
                check(s == TorState.Online) { "Tor: $s; proxied ${proxy.targets}, refused ${proxy.refused}\n" + tor.recentLog().joinToString("\n") }
                println("bootstrap via proxy ($which): ${(System.currentTimeMillis() - started) / 1000} s, " +
                    "${proxy.targets.size} connections through it, ${proxy.refused.size} refused")
                assertTrue(proxy.targets.isNotEmpty())
                assertEquals(server, tor.usingProxy)
                val torrc = File(dir, "tor/torrc").readText()
                assertFalse("the proxy is given over the control port", "HTTPSProxy" in torrc || "p@ss" in torrc)
                assertTrue("the real password stays in Kumo", tor.getInfo("config/text")?.contains("p@ss") != true)
            } finally {
                tor.stop()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `relay - adds the real password upstream, refuses clients without the local one`() {
        val echo = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        Thread {
            while (!echo.isClosed) {
                val s = runCatching { echo.accept() }.getOrNull() ?: break
                Thread { s.use { it.getOutputStream().write(it.getInputStream().readNBytes(5)) } }.start()
            }
        }.apply { isDaemon = true }.start()
        ConnectProxy(auth = "mario:p@ss w/rd%:", anyPort = true).use { office ->
            app.kumo.desktop.tor.ProxyRelay(ProxyServer(ProxyType.HTTP, "127.0.0.1", office.port), "mario", "p@ss w/rd%:").use { relay ->
                fun connect(credential: String?): Pair<String, String?> = Socket("127.0.0.1", relay.local.port).use { s ->
                    s.soTimeout = 10_000
                    val auth = credential?.let { "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString(it.toByteArray()) + "\r\n" }.orEmpty()
                    s.getOutputStream().write("CONNECT 127.0.0.1:${echo.localPort} HTTP/1.1\r\n$auth\r\n".toByteArray())
                    val r = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val status = r.readLine()
                    while (r.readLine()?.isNotEmpty() == true) Unit
                    if (!status.contains(" 200 ")) return status to null
                    s.getOutputStream().write("hello".toByteArray())
                    status to CharArray(5).also { r.read(it) }.concatToString()
                }
                assertTrue(connect(null).first.contains("407"))
                assertTrue(connect("kumo:wrong").first.contains("407"))
                assertEquals("hello", connect("${relay.localUser}:${relay.localPassword}").second)
                assertEquals(listOf("127.0.0.1:${echo.localPort}"), office.targets)
                assertTrue("URL-safe local credential", relay.localPassword.all { it in '0'..'9' || it in 'a'..'f' })
            }
        }
        echo.close()
    }

    /** A proxy that refuses everything: Tor must not get out some other way (opt-in, 60 s). */
    @Test
    fun `real Tor never goes around a proxy that refuses`() = runBlocking {
        assumeTrue(System.getenv("KUMO_PROXY_TEST") != null)
        ConnectProxy(auth = "nobody:knows").use { proxy ->
            val dir = TestDirs.create("kumo-proxy-refuse")
            val tor = TorRuntime(dir, { BridgePlan.Direct }, { ProxyPlan.Use(ProxyServer(ProxyType.HTTP, "127.0.0.1", proxy.port)) })
            try {
                runCatching { withTimeout(60_000) { tor.start() } }
                assertTrue("Tor connected around the proxy", tor.state.value != TorState.Online)
                assertTrue("Tor tried the proxy", proxy.refused.isNotEmpty())
                println("refused through proxy: ${proxy.refused.size}, state ${tor.state.value}")
            } finally {
                tor.stop()
                dir.deleteRecursively()
            }
        }
    }
}
