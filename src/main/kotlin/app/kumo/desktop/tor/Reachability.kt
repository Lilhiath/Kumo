package app.kumo.desktop.tor

import java.net.NetworkInterface

/**
 * What to do after a self-check of our own onion, as on the phone: two failures in a row mean
 * nobody can reach us (introduction points down, stale descriptor), so the onion service is
 * republished with a fresh Tor identity; if it is still unreachable after that, the fault is in
 * Tor's state (guards) and Tor starts with a clean one next time.
 */
class SelfCheckPolicy {
    enum class Action { NONE, REPUBLISH, RESET_STATE }

    private var fails = 0
    private var republished = false

    val failures: Int get() = fails

    fun onReachable() {
        fails = 0
        republished = false
    }

    fun onUnreachable(): Action {
        fails++
        if (fails < 2) return Action.NONE
        fails = 0
        return if (republished) Action.RESET_STATE else { republished = true; Action.REPUBLISH }
    }
}

/**
 * Consecutive failed Tor connections (to any contact or to the linked phone): after a few, Tor's
 * cache of onion descriptors is cleared with NEWNYM, at most once every 10 minutes. A contact who
 * restarted keeps new introduction points that the old cached descriptor does not know.
 */
class ConnectFailures(
    private val now: () -> Long = System::currentTimeMillis,
    private val after: Int = 3,
    private val minInterval: Long = 10 * 60_000L,
) {
    private var count = 0
    private var last = 0L

    /** true = time for NEWNYM. Failures without a usable network say nothing about Tor: not counted. */
    @Synchronized
    fun report(ok: Boolean, networkUsable: Boolean): Boolean {
        if (ok) { count = 0; return false }
        if (!networkUsable) return false
        if (++count < after) return false
        val t = now()
        if (last != 0L && t - last < minInterval) return false
        count = 0
        last = t
        return true
    }

    @Synchronized
    fun reset() { count = 0 }
}

/** Local view of the network, without any traffic: only the interfaces of this computer. */
object LocalNetwork {
    /**
     * Changes when the computer changes network (Wi-Fi, cable, VPN). Only a hash is kept in memory,
     * never the addresses themselves, and nothing is logged.
     */
    fun fingerprint(): Int = runCatching {
        NetworkInterface.networkInterfaces().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses() }
            .map { it.hostAddress }
            .sorted().toList().hashCode()
    }.getOrDefault(0)

    /** At least one interface with a routable address (link-local only = no real network). */
    fun hasNetwork(): Boolean = runCatching {
        NetworkInterface.networkInterfaces().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses() }
            .anyMatch { !it.isLinkLocalAddress && !it.isLoopbackAddress }
    }.getOrDefault(true)
}
