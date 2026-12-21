package app.kumo.desktop.tor

import app.kumo.desktop.t

import app.kumo.desktop.SecretVault
import java.io.File

/**
 * Tor bridges, for networks where Tor is blocked (company firewalls, some countries): entry points
 * into Tor that are not publicly listed, with a pluggable transport (obfs4, Snowflake...) that makes
 * the traffic look like something else. Off by default: without blocking, direct Tor is faster.
 * Same choices and rules as the phone (com.example.tuio.net.Bridges).
 */
enum class BridgeMode {
    OFF, SNOWFLAKE, OBFS4, CUSTOM,
    /** Tor Browser's built-in meek: HTTPS to a big CDN, it looks like visiting a website. */
    MEEK,
    /** WebTunnel bridges pasted by the user: HTTPS to an ordinary-looking website. */
    WEBTUNNEL;

    /** Modes whose bridge lines the user pastes (sealed in the vault). */
    val pasted: Boolean get() = this == CUSTOM || this == WEBTUNNEL
}

/** How Tor connects: directly, through these bridges, or not at all yet (and why). */
sealed interface BridgePlan {
    data object Direct : BridgePlan
    data class Use(val lines: List<String>) : BridgePlan
    data class Blocked(val reason: String) : BridgePlan
}

object Bridges {
    private const val MAX_LINES = 20

    /**
     * Tor Browser's built-in bridges, from pt_config.json of the Tor Expert Bundle 16.0.4 (the same
     * signed release lyrebird comes from). If they stop working, ask bridges.torproject.org (or
     * bridges@torproject.org) for new ones and paste them as custom bridges.
     */
    val BUILTIN_OBFS4 = listOf(
        "obfs4 37.218.245.14:38224 D9A82D2F9C2F65A18407B1D2B764F130847F8B5D cert=bjRaMrr1BRiAW8IE9U5z27fQaYgOhX1UCmOpg2pFpoMvo6ZgQMzLsaTzzQNTlm7hNcb+Sg iat-mode=0",
        "obfs4 209.148.46.65:443 74FAD13168806246602538555B5521A0383A1875 cert=ssH+9rP8dG2NLDN2XuFw63hIO/9MNNinLmxQDpVa+7kTOa9/m+tGWT1SmSYpQ9uTBGa6Hw iat-mode=0",
        "obfs4 146.57.248.225:22 10A6CD36A537FCE513A322361547444B393989F0 cert=K1gDtDAIcUfeLqbstggjIw2rtgIKqdIhUlHp82XRqNSq/mtAjp1BIC9vHKJ2FAEpGssTPw iat-mode=0",
        "obfs4 45.145.95.6:27015 C5B7CD6946FF10C5B3E89691A7D3F2C122D2117C cert=TD7PbUO0/0k6xYHMPW3vJxICfkMZNdkRrb63Zhl5j9dW3iRGiCx0A7mPhe5T2EDzQ35+Zw iat-mode=0",
        "obfs4 51.222.13.177:80 5EDAC3B810E12B01F6FD8050D2FD3E277B289A08 cert=2uplIpLQ0q9+0qMFrK5pkaYRDOe460LL9WHBvatgkuRr/SL31wBOEupaMMJ6koRE6Ld0ew iat-mode=0",
        "obfs4 212.83.43.95:443 BFE712113A72899AD685764B211FACD30FF52C31 cert=ayq0XzCwhpdysn5o0EyDUbmSOx3X/oTEbzDMvczHOdBJKlvIdHHLJGkZARtT4dcBFArPPg iat-mode=1",
        "obfs4 212.83.43.74:443 39562501228A4D5E27FCA4C0C81A01EE23AE3EE4 cert=PBwr+S8JTVZo6MPdHnkTwXJPILWADLqfMGoVvhZClMq/Urndyd42BwX9YFJHZnBB3H0XCw iat-mode=1",
    )

    /**
     * Tor Browser's built-in meek bridge (moat circumvention/builtin, 2026-12-21): lyrebird talks
     * HTTPS to the CDN, which forwards to Tor's meek server. Slow, but to the network (and to a
     * company proxy) it is a connection to an ordinary website on port 443.
     */
    val BUILTIN_MEEK = listOf(
        "meek_lite 192.0.2.20:80 url=https://1603026938.rsc.cdn77.org front=www.phpmyadmin.net utls=HelloRandomizedALPN",
    )

    /** Where to ask for WebTunnel bridges (there are no built-in ones: each is a private website). */
    const val WEBTUNNEL_URL = "https://bridges.torproject.org/bridges?transport=webtunnel"

    // Fronts as in moat circumvention/builtin of 2026-12-21.
    private const val SNOWFLAKE_TAIL = "url=https://1098762253.rsc.cdn77.org/ fronts=app.datapacket.com,cdn.kde.org,www.phpmyadmin.net " +
        "ice=stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478,stun:stun.mixvoip.com:3478," +
        "stun:stun.telnyx.com:3478,stun:stun.hot-chilli.net:3478,stun:stun.fitauto.ru:3478,stun:stun.m-online.net:3478 " +
        "utls-imitate=hellorandomizedalpn"
    val BUILTIN_SNOWFLAKE = listOf(
        "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 fingerprint=2B280B23E1107BB62ABFC40DDCC8824814F80A72 $SNOWFLAKE_TAIL",
        "snowflake 192.0.2.4:80 8838024498816A039FCBBAB14E6F40A0843051FA fingerprint=8838024498816A039FCBBAB14E6F40A0843051FA $SNOWFLAKE_TAIL",
    )

    /** Transports lyrebird provides (other line types are discarded). */
    val TRANSPORTS = setOf("obfs4", "snowflake", "webtunnel", "meek_lite")

    /**
     * Lines pasted by the user (from bridges.torproject.org, an email or a friend): one per line,
     * with or without a leading "Bridge ". Only valid ones are kept: a known transport or a plain
     * "IP:port FINGERPRINT" bridge, printable ASCII only, so nothing can add other options to Tor.
     */
    fun parse(text: String): List<String> = text.lineSequence()
        .map { it.trim().removePrefix("Bridge ").removePrefix("bridge ").trim() }
        .filter { it.isNotEmpty() && it.length <= 2000 && it.all { c -> c.code in 0x21..0x7E || c == ' ' } }
        .filter { line ->
            val first = line.substringBefore(' ')
            first in TRANSPORTS || first.matches(Regex("""\[?[0-9A-Fa-f:.]+]?:\d{1,5}"""))
        }
        .distinct().take(MAX_LINES).toList()

    /** Only the WebTunnel lines of a pasted text (see [parse]). */
    fun webTunnel(text: String): List<String> = parse(text).filter { transportOf(it) == "webtunnel" }

    /** Transport of a line (null = plain bridge, no transport needed). */
    fun transportOf(line: String): String? = line.substringBefore(' ').takeIf { it in TRANSPORTS }

    /** lyrebird bundled with the app (null = not in this build: bridges with a transport can't work). */
    fun lyrebird(): File? = NativeTools.lyrebird()
}

/**
 * The bridge choice of this computer. Tor needs it before the app is unlocked, so the MODE is a
 * plain file (it only says "bridges of this kind are used", as the network can already see); the
 * custom lines, which are secret bridge addresses, are sealed in the vault. While the vault is
 * locked (portable version before the passphrase) custom bridges are not readable: Tor waits.
 */
class BridgeSettings(private val dir: File, private val vault: () -> SecretVault) {
    private val modeFile get() = File(dir, "bridges.mode")

    /** The proxy in front of Tor (see Proxy.kt): with the bridges, how Tor reaches the network. */
    val proxy = ProxySettings(dir, vault)

    val mode: BridgeMode
        get() = runCatching { BridgeMode.valueOf(modeFile.readText().trim()) }.getOrDefault(BridgeMode.OFF)

    /** The custom lines as typed ("" = none; null = sealed but not readable now: vault locked). */
    fun customText(): String? = pastedText(BridgeMode.CUSTOM)

    /** The lines pasted for [mode] (CUSTOM or WEBTUNNEL), as [customText]. */
    fun pastedText(mode: BridgeMode): String? {
        val name = fileOf(mode) ?: return ""
        if (!File(dir, name).exists()) return ""
        return runCatching { vault().read(name) }.getOrNull()?.toString(Charsets.UTF_8)
    }

    /**
     * [text]: the lines pasted for [mode] (CUSTOM or WEBTUNNEL; ignored for the others); null =
     * leave the sealed lines as they are (e.g. not readable while locked).
     */
    fun save(mode: BridgeMode, text: String?) {
        val name = fileOf(mode)
        when {
            text == null || name == null -> Unit
            text.isNotBlank() -> vault().write(name, text.trim().toByteArray())
            else -> vault().delete(name)
        }
        dir.mkdirs()
        val tmp = File(dir, "bridges.mode.tmp")
        tmp.writeText(mode.name)
        SecretVault.ownerOnly(tmp)
        if (!tmp.renameTo(modeFile)) { modeFile.delete(); tmp.renameTo(modeFile) }
    }

    /** What Tor must do now. Once bridges are chosen, nothing ever falls back to direct Tor. */
    fun plan(): BridgePlan = when (mode) {
        BridgeMode.OFF -> BridgePlan.Direct
        BridgeMode.SNOWFLAKE -> BridgePlan.Use(Bridges.BUILTIN_SNOWFLAKE)
        BridgeMode.OBFS4 -> BridgePlan.Use(Bridges.BUILTIN_OBFS4)
        BridgeMode.MEEK -> BridgePlan.Use(Bridges.BUILTIN_MEEK)
        BridgeMode.CUSTOM -> when (val text = customText()) {
            null -> BridgePlan.Blocked(t("Sblocca Kumo per usare i bridge personalizzati"))
            else -> Bridges.parse(text).takeIf { it.isNotEmpty() }?.let { BridgePlan.Use(it) }
                ?: BridgePlan.Blocked(t("Nessun bridge personalizzato valido"))
        }
        BridgeMode.WEBTUNNEL -> when (val text = pastedText(BridgeMode.WEBTUNNEL)) {
            null -> BridgePlan.Blocked(t("Sblocca Kumo per usare i bridge personalizzati"))
            else -> Bridges.webTunnel(text).takeIf { it.isNotEmpty() }?.let { BridgePlan.Use(it) }
                ?: BridgePlan.Blocked(t("Nessun bridge WebTunnel valido"))
        }
    }

    private fun fileOf(mode: BridgeMode) = when (mode) {
        BridgeMode.CUSTOM -> CUSTOM
        BridgeMode.WEBTUNNEL -> WEBTUNNEL
        else -> null
    }

    private companion object {
        const val CUSTOM = "bridges.custom"
        const val WEBTUNNEL = "bridges.webtunnel"
    }
}
