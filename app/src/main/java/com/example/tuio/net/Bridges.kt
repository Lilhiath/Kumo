package com.example.tuio.net

import android.content.Context
import androidx.core.content.edit

/**
 * Bridge Tor: per le reti (o i paesi) dove Tor è bloccato. Un bridge è un punto d'ingresso nella
 * rete Tor non elencato pubblicamente; i "pluggable transport" (obfs4, Snowflake) fanno sembrare
 * il traffico qualcos'altro. Spenti di default: senza blocchi Tor diretto è più veloce.
 *
 * Valgono solo per il traffico via Tor (Invisibile, gruppi e il ripiego delle chat Veloci); il
 * collegamento diretto delle chat Veloci non passa da Tor.
 *
 * Le scelte sono salvate nelle preferenze private dell'app (servono prima che Tor parta).
 */
enum class BridgeMode { OFF, SNOWFLAKE, OBFS4, CUSTOM }

object Bridges {
    private const val PREFS = "tor_bridges"
    private const val K_MODE = "mode"
    private const val K_CUSTOM = "custom"
    private const val MAX_LINES = 20

    /**
     * Bridge integrati di Tor Browser (bridges.torproject.org/moat/circumvention/builtin,
     * 23/11/2026). Se smettono di funzionare, se ne chiedono di nuovi a bridges.torproject.org o
     * via email a bridges@torproject.org e si incollano in "Bridge personalizzati".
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

    /** Trasporti che sappiamo usare (gli altri tipi di riga vengono scartati). */
    val TRANSPORTS = setOf("obfs4", "snowflake", "webtunnel", "meek_lite")

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mode(context: Context): BridgeMode =
        runCatching { BridgeMode.valueOf(prefs(context).getString(K_MODE, null) ?: "OFF") }.getOrDefault(BridgeMode.OFF)

    fun customText(context: Context): String = prefs(context).getString(K_CUSTOM, "").orEmpty()

    /** Salva subito su disco: subito dopo si riavvia l'app per applicarla. */
    fun save(context: Context, mode: BridgeMode, custom: String) =
        prefs(context).edit(commit = true) { putString(K_MODE, mode.name); putString(K_CUSTOM, custom.trim()) }

    /** Righe dei bridge da usare ora (vuoto = Tor diretto). */
    fun activeLines(context: Context): List<String> = when (mode(context)) {
        BridgeMode.OFF -> emptyList()
        BridgeMode.SNOWFLAKE -> BUILTIN_SNOWFLAKE
        BridgeMode.OBFS4 -> BUILTIN_OBFS4
        BridgeMode.CUSTOM -> parse(customText(context))
    }

    /**
     * Righe incollate dall'utente (da bridges.torproject.org, email o un amico): una per riga,
     * con o senza "Bridge " davanti. Tenute solo quelle valide: un trasporto noto oppure un bridge
     * semplice "IP:porta IMPRONTA". Mai caratteri che potrebbero aggiungere altre opzioni a Tor.
     */
    fun parse(text: String): List<String> = text.lineSequence()
        .map { it.trim().removePrefix("Bridge ").removePrefix("bridge ").trim() }
        .filter { it.isNotEmpty() && it.length <= 2000 && it.all { c -> c.code in 0x21..0x7E || c == ' ' } }
        .filter { line ->
            val first = line.substringBefore(' ')
            first in TRANSPORTS || first.matches(Regex("""\[?[0-9A-Fa-f:.]+]?:\d{1,5}"""))
        }
        .distinct().take(MAX_LINES).toList()

    /** Trasporto di una riga (null = bridge semplice, non serve un trasporto). */
    fun transportOf(line: String): String? = line.substringBefore(' ').takeIf { it in TRANSPORTS }
}
