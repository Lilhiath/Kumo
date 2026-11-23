package com.example.tuio.net

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.example.tuio.crypto.Onion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.freehaven.tor.control.TorControlCommands
import org.torproject.jni.TorService

/** Stato della rete Tor, mostrato in UI. */
sealed interface TorState {
    data object Off : TorState
    data class Starting(val progress: Int, val summary: String) : TorState
    data object Online : TorState
    data class Error(val message: String) : TorState
}

/**
 * Tor integrato nell'app (nessuna app esterna come Orbot richiesta).
 * - Pubblica i nostri onion service: chi conosce la nostra chiave può raggiungerci ovunque,
 *   anche dietro NAT o rete mobile, senza alcun server e senza conoscere il nostro IP.
 * - Espone un proxy SOCKS locale per collegarsi agli onion service dei contatti.
 */
class TorRuntime(private val context: Context) {

    private val _state = MutableStateFlow<TorState>(TorState.Off)
    val state: StateFlow<TorState> = _state.asStateFlow()

    @Volatile private var service: TorService? = null
    private val published = mutableSetOf<String>()
    private val mutex = Mutex()
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as TorService.LocalBinder).service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            _state.value = TorState.Error("Tor si è fermato")
        }
    }

    val socksPort: Int? get() = service?.socksPort?.takeIf { it > 0 && _state.value == TorState.Online }

    /** Avvia Tor (una volta per processo) e attende il primo circuito. */
    suspend fun start() = mutex.withLock {
        if (_state.value == TorState.Online) return@withLock
        _state.value = TorState.Starting(0, "Avvio di Tor")
        if (!bound) {
            applyPendingStateReset()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { writeTorrc(bridgeConfig()) }
            bound = context.bindService(Intent(context, TorService::class.java), connection, Context.BIND_AUTO_CREATE)
        }
        while (true) {
            val s = service
            val control = s?.torControlConnection
            if (control != null && s.socksPort > 0) {
                val established = runCatching { control.getInfo("status/circuit-established") }.getOrNull()
                if (established?.trim() == "1") break
                val phase = runCatching { control.getInfo("status/bootstrap-phase") }.getOrNull().orEmpty()
                val progress = Regex("""PROGRESS=(\d+)""").find(phase)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val summary = Regex("""SUMMARY="([^"]*)"""").find(phase)?.groupValues?.get(1) ?: "Connessione alla rete Tor"
                _state.value = TorState.Starting(progress, summary)
            }
            delay(1_000)
        }
        _state.value = TorState.Online
    }

    /**
     * Pubblica un onion service con la nostra chiave: la porta virtuale 80 viene inoltrata a
     * [localPort] su 127.0.0.1. Restituisce l'indirizzo .onion.
     */
    suspend fun publish(seed: ByteArray, publicKey: ByteArray, localPort: Int): String = mutex.withLock {
        val address = Onion.address(publicKey)
        if (address in published) return@withLock address
        val control = requireNotNull(service?.torControlConnection) { "Tor non avviato" }
        val reply = control.addOnion(Onion.torKeyBlob(seed), mapOf(VIRTUAL_PORT to "127.0.0.1:$localPort"))
        val serviceId = reply[TorControlCommands.HS_ADDRESS]
        if (serviceId != null && "$serviceId.onion" != address) {
            Log.e(TAG, "Indirizzo onion calcolato diverso da quello di Tor: $address / $serviceId")
        }
        published += address
        address
    }

    /**
     * Ripubblica un onion service: lo stesso indirizzo, ma Tor sceglie nuovi punti di ingresso e
     * carica un nuovo descrittore. Serve quando nessuno riesce più a raggiungerci (punti di
     * ingresso caduti, descrittore non aggiornato) senza dover riavviare l'app.
     */
    suspend fun republish(seed: ByteArray, publicKey: ByteArray, localPort: Int): String {
        val address = Onion.address(publicKey)
        mutex.withLock {
            val control = service?.torControlConnection ?: return address
            runCatching { control.delOnion(address.removeSuffix(".onion")) }
                .onFailure { Log.w(TAG, "DEL_ONION non riuscito: ${it.message}") }
            published -= address
        }
        return publish(seed, publicKey, localPort)
    }

    /**
     * "Nuova identità" di Tor: circuiti nuovi per i prossimi collegamenti e, soprattutto, svuota la
     * cache dei descrittori degli onion dei contatti e dei punti di ingresso falliti. Se un contatto
     * ha riavviato il telefono, il vecchio descrittore in cache punta a ingressi che non esistono più
     * e Tor continuerebbe a provarli per ore. Tor stesso la limita a una ogni 10 secondi.
     */
    fun newIdentity() {
        runCatching { service?.torControlConnection?.signal("NEWNYM") }
            .onFailure { Log.w(TAG, "NEWNYM non riuscito: ${it.message}") }
    }

    /**
     * Il telefono resta irraggiungibile anche dopo aver ripubblicato gli onion: al prossimo avvio si
     * riparte con uno stato di Tor pulito (guardie nuove), come dopo una reinstallazione. Lo stato
     * di Tor sopravvive agli aggiornamenti dell'app e può contenere guardie difettose o non più in
     * rete. Chiavi, contatti e messaggi non c'entrano: sono di Kumo, non di Tor.
     */
    fun requestStateReset() {
        runCatching { resetFlag().createNewFile() }
    }

    private fun resetFlag() = java.io.File(context.filesDir, "tor_state_reset")

    private fun applyPendingStateReset() {
        val flag = resetFlag()
        if (!flag.exists()) return
        // app_TorService/data/state: guardie scelte, statistiche dei circuiti. La cache della rete
        // (consenso, descrittori) resta: si riscarica comunque da sola quando scade.
        val state = java.io.File(java.io.File(context.getDir("TorService", Context.MODE_PRIVATE), "data"), "state")
        val ok = !state.exists() || state.delete()
        Log.i(TAG, "Stato di Tor azzerato: ${if (ok) "guardie nuove" else "non riuscito"}")
        flag.delete()
    }

    /** Tor risponde ancora ai comandi? (false = il processo di Tor si è fermato o è bloccato). */
    fun isAlive(): Boolean {
        val control = service?.torControlConnection ?: return false
        return runCatching { control.getInfo("version") != null }.getOrDefault(false)
    }

    /** Stato interno di Tor (per i log di diagnosi). */
    fun diagnostics(): String {
        val control = service?.torControlConnection ?: return "no control"
        fun info(key: String) = runCatching { control.getInfo(key)?.trim() }.getOrElse { "err:${it.message}" }
        return "state=${_state.value} circuit=${info("status/circuit-established")} liveness=${info("network-liveness")} " +
            "dormant=${info("dormant")} onions=${info("onions/current")?.lines()?.size}"
    }

    /**
     * Configurazione Tor rafforzata (sovrascrive i default di tor-android):
     * - SOCKS su porta casuale, solo locale, con un circuito separato per ogni destinazione:
     *   i collegamenti verso contatti diversi non condividono circuiti e non sono correlabili.
     * - Nessun proxy HTTP: non serve e sarebbe una porta in più aperta sul telefono.
     * - Meno scritture su disco.
     * - Le guardie (primo nodo dei circuiti) che fanno fallire troppi circuiti vengono scartate:
     *   Tor le tiene per mesi e, sopravvivendo agli aggiornamenti dell'app, una guardia difettosa
     *   può rendere il telefono irraggiungibile finché non la cambia.
     */
    private fun writeTorrc(bridges: String) = runCatching {
        TorService.getTorrc(context).writeText(
            """
            SocksPort 127.0.0.1:auto IsolateDestAddr IsolateDestPort
            HTTPTunnelPort 0
            AvoidDiskWrites 1
            SafeLogging 1
            """.trimIndent() + "\n" + bridges +
                // Solo build di debug: log di Tor in logcat (tag "Tor") per la diagnosi.
                (if (com.example.tuio.BuildConfig.DEBUG) "Log notice syslog\n" else "")
        )
    }.onFailure { Log.e(TAG, "Impossibile scrivere torrc", it) }

    /** Trasporti dei bridge (obfs4, Snowflake...) nello stesso processo: uno solo per app. */
    private val transports by lazy {
        IPtProxy.Controller(
            java.io.File(context.filesDir, "pt").apply { mkdirs() }.path, false, false, "",
            object : IPtProxy.OnTransportEvents {
                override fun connected(name: String?) { Log.i(TAG, "Bridge: $name collegato") }
                override fun error(name: String?, error: java.lang.Exception?) { Log.w(TAG, "Bridge: $name errore ${error?.javaClass?.simpleName}") }
                // Chiamato a ogni sessione chiusa (Tor ne apre e chiude): il trasporto resta in ascolto.
                override fun stopped(name: String?, error: java.lang.Exception?) { if (error != null) Log.w(TAG, "Bridge: $name sessione chiusa con errore") }
            },
        ).apply {
            snowflakeBrokerUrl = Bridges.SNOWFLAKE_URL
            snowflakeFrontDomains = Bridges.SNOWFLAKE_FRONTS
            snowflakeIceServers = Bridges.SNOWFLAKE_ICE
        }
    }

    /** Bridge attivi (Impostazioni): avvia i trasporti necessari e restituisce le righe per torrc. */
    private fun bridgeConfig(): String = runCatching {
        val lines = Bridges.activeLines(context)
        if (lines.isEmpty()) return@runCatching ""
        val plugins = lines.mapNotNull(Bridges::transportOf).toSet().mapNotNull { name ->
            runCatching {
                transports.start(name, "")
                val port = transports.port(name)
                if (port > 0) "ClientTransportPlugin $name socks5 127.0.0.1:$port" else null
            }.onFailure { Log.w(TAG, "Trasporto $name non avviato: ${it.message}") }.getOrNull()
        }
        // Anche se nessun trasporto parte, MAI ripiegare su Tor diretto in silenzio: chi ha scelto i
        // bridge può trovarsi dove usare Tor apertamente è rischioso. Meglio non collegarsi.
        val usable = lines.filter { l -> Bridges.transportOf(l).let { t -> t == null || plugins.any { it.startsWith("ClientTransportPlugin $t ") } } }
            .ifEmpty { lines }
        Log.i(TAG, "Bridge attivi: ${usable.size} (${Bridges.mode(context)})")
        (listOf("UseBridges 1") + plugins + usable.map { "Bridge $it" }).joinToString("\n", postfix = "\n")
    }.onFailure { Log.e(TAG, "Configurazione bridge non riuscita", it) }
        .getOrElse { if (Bridges.mode(context) == BridgeMode.OFF) "" else "UseBridges 1\n" } // fallisce chiuso

    companion object {
        const val VIRTUAL_PORT = 80
        private const val TAG = "TorRuntime"
    }
}
