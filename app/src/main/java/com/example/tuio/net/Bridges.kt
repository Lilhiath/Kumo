package com.example.tuio.net

import android.content.Context
import androidx.core.content.edit

/**
 * Tor bridges: for networks (or countries) where Tor is blocked. A bridge is an entry point into
 * the Tor network that is not publicly listed; "pluggable transports" (obfs4, Snowflake) make the
 * traffic look like something else. Off by default: without blocking, direct Tor is faster.
 *
 * They apply only to traffic over Tor (Invisible, groups and the Fast chats' fallback); the
 * direct connection of Fast chats does not go through Tor.
 *
 * The choices are saved in the app's private preferences (they are needed before Tor starts).
 */
enum class BridgeMode { OFF, SNOWFLAKE, OBFS4, CUSTOM }

object Bridges {
    private const val PREFS = "tor_bridges"
    private const val K_MODE = "mode"
    private const val K_CUSTOM = "custom"
    private const val MAX_LINES = 20

    /**
     * Tor Browser's built-in bridges (bridges.torproject.org/moat/circumvention/builtin,
     * 23/11/2026). If they stop working, request new ones from bridges.torproject.org or by
     * email to bridges@torproject.org and paste them into "Custom bridges".
     */
    private val BUILTIN_OBFS4 = listOf(
        "obfs4 146.57.248.225:22 10A6CD36A537FCE513A322361547444B393989F0 cert=K1gDtDAIcUfeLqbstggjIw2rtgIKqdIhUlHp82XRqNSq/mtAjp1BIC9vHKJ2FAEpGssTPw iat-mode=0",
        "obfs4 51.222.13.177:80 5EDAC3B810E12B01F6FD8050D2FD3E277B289A08 cert=2uplIpLQ0q9+0qMFrK5pkaYRDOe460LL9WHBvatgkuRr/SL31wBOEupaMMJ6koRE6Ld0ew iat-mode=0",
        "obfs4 212.83.43.95:443 BFE712113A72899AD685764B211FACD30FF52C31 cert=ayq0XzCwhpdysn5o0EyDUbmSOx3X/oTEbzDMvczHOdBJKlvIdHHLJGkZARtT4dcBFArPPg iat-mode=1",
        "obfs4 37.218.245.14:38224 D9A82D2F9C2F65A18407B1D2B764F130847F8B5D cert=bjRaMrr1BRiAW8IE9U5z27fQaYgOhX1UCmOpg2pFpoMvo6ZgQMzLsaTzzQNTlm7hNcb+Sg iat-mode=0",
    )

    internal const val SNOWFLAKE_URL = "https://1098762253.rsc.cdn77.org/"
    internal const val SNOWFLAKE_FRONTS = "app.datapacket.com,www.datapacket.com"
    internal const val SNOWFLAKE_ICE = "stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478," +
        "stun:stun.mixvoip.com:3478,stun:stun.telnyx.com:3478,stun:stun.hot-chilli.net:3478,stun:stun.fitauto.ru:3478,stun:stun.m-online.net:3478"
    private val BUILTIN_SNOWFLAKE = listOf(
        "snowflake 192.0.2.4:80 8838024498816A039FCBBAB14E6F40A0843051FA fingerprint=8838024498816A039FCBBAB14E6F40A0843051FA " +
            "url=$SNOWFLAKE_URL fronts=$SNOWFLAKE_FRONTS ice=$SNOWFLAKE_ICE utls-imitate=hellorandomizedalpn",
        "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 fingerprint=2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
            "url=$SNOWFLAKE_URL fronts=$SNOWFLAKE_FRONTS ice=$SNOWFLAKE_ICE utls-imitate=hellorandomizedalpn",
    )

    /** Transports we know how to use (other line types are discarded). */
    val TRANSPORTS = setOf("obfs4", "snowflake", "webtunnel", "meek_lite")

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mode(context: Context): BridgeMode =
        runCatching { BridgeMode.valueOf(prefs(context).getString(K_MODE, null) ?: "OFF") }.getOrDefault(BridgeMode.OFF)

    fun customText(context: Context): String = prefs(context).getString(K_CUSTOM, "").orEmpty()

    /** Saves to disk immediately: right after, the app restarts to apply it. */
    fun save(context: Context, mode: BridgeMode, custom: String) =
        prefs(context).edit(commit = true) { putString(K_MODE, mode.name); putString(K_CUSTOM, custom.trim()) }

    /** Bridge lines to use now (empty = direct Tor). */
    fun activeLines(context: Context): List<String> = when (mode(context)) {
        BridgeMode.OFF -> emptyList()
        BridgeMode.SNOWFLAKE -> BUILTIN_SNOWFLAKE
        BridgeMode.OBFS4 -> BUILTIN_OBFS4
        BridgeMode.CUSTOM -> parse(customText(context))
    }

    /**
     * Lines pasted by the user (from bridges.torproject.org, email or a friend): one per line,
     * with or without a leading "Bridge ". Only valid ones are kept: a known transport or a plain
     * "IP:port FINGERPRINT" bridge. Never characters that could add other options to Tor.
     */
    fun parse(text: String): List<String> = text.lineSequence()
        .map { it.trim().removePrefix("Bridge ").removePrefix("bridge ").trim() }
        .filter { it.isNotEmpty() && it.length <= 2000 && it.all { c -> c.code in 0x21..0x7E || c == ' ' } }
        .filter { line ->
            val first = line.substringBefore(' ')
            first in TRANSPORTS || first.matches(Regex("""\[?[0-9A-Fa-f:.]+]?:\d{1,5}"""))
        }
        .distinct().take(MAX_LINES).toList()

    /** Transport of a line (null = plain bridge, no transport needed). */
    fun transportOf(line: String): String? = line.substringBefore(' ').takeIf { it in TRANSPORTS }
}
