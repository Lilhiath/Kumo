package com.example.tuio

import android.app.Application
import com.example.tuio.crypto.IdentityManager
import com.example.tuio.crypto.KeyVault
import com.example.tuio.data.AttachmentStore
import com.example.tuio.data.SecureDatabase
import com.example.tuio.data.SettingsStore
import com.example.tuio.data.TuIoRepository
import com.example.tuio.net.ConnectionManager
import com.example.tuio.net.Notifier
import com.example.tuio.net.TorRuntime
import com.example.tuio.security.AppLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

class TuIoApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // Processo isolato di decodifica delle immagini (DecoderService): niente dati, niente rete,
        // nessun accesso ai file. Non va inizializzato nulla. NB: il nome del processo isolato
        // è "app.kumo.messenger:decoder:<classe del servizio>" (non finisce con ":decoder"):
        // si usa il controllo di Android fatto apposta, più il nome come riserva.
        if (android.os.Process.isIsolated() || getProcessName().contains(":decoder")) return
        container = AppContainer(this)
        // Registro degli errori: senza dati personali, cifrato sul telefono, si invia solo a scelta.
        // Mai bloccare l'avvio dell'app per lui.
        runCatching { com.example.tuio.diag.CrashLog.install(container.vault) }
        // Le copie in chiaro aperte con altre app non sopravvivono a un riavvio.
        container.attachments.clearViewCache()
        // Foto/video ridotti rimasti a metà (app chiusa durante la preparazione).
        com.example.tuio.media.MediaCompressor.clearTemp(this)
    }
}

/** Testo e/o file condivisi da un'altra app ("Condividi → Kumo"). */
class SharePayload(val text: String?, val uris: List<android.net.Uri>)

/** Dipendenze dell'app (DI manuale). Gli oggetti pesanti sono creati solo al primo uso. */
class AppContainer(app: Application) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val vault by lazy { KeyVault(app) }
    val identity by lazy { IdentityManager(vault) }
    val settings = SettingsStore(app)
    val appLock = AppLock(settings, appScope)
    val readReceipts: StateFlow<Boolean> = settings.readReceipts.stateIn(appScope, SharingStarted.Eagerly, true)
    val autoDownloadImages: StateFlow<Boolean> = settings.autoDownloadImages.stateIn(appScope, SharingStarted.Eagerly, true)
    val autoDownloadVideos: StateFlow<Boolean> = settings.autoDownloadVideos.stateIn(appScope, SharingStarted.Eagerly, true)
    val warnLinks: StateFlow<Boolean> = settings.warnLinks.stateIn(appScope, SharingStarted.Eagerly, true)
    val warnOpenExternal: StateFlow<Boolean> = settings.warnOpenExternal.stateIn(appScope, SharingStarted.Eagerly, true)
    val groupHub: StateFlow<Boolean> = settings.groupHub.stateIn(appScope, SharingStarted.Eagerly, true)
    /** Foto e video inviati in qualità originale (false = ridotti, molto più veloci via Tor). */
    val sendHd: StateFlow<Boolean> = settings.sendHd.stateIn(appScope, SharingStarted.Eagerly, false)
    /** Messaggi a tempo per tutte le chat (ms, 0 = spenti). */
    val defaultTimer: StateFlow<Long> = settings.defaultTimer.stateIn(appScope, SharingStarted.Eagerly, 0L)

    /** Scaricare subito un file di questo tipo? Immagini e video secondo le impostazioni, il resto sì. */
    fun autoDownload(mime: String?): Boolean = when {
        mime?.startsWith("image/") == true -> autoDownloadImages.value
        mime?.startsWith("video/") == true -> autoDownloadVideos.value
        else -> true
    }
    val attachments = AttachmentStore(app)
    val notifier by lazy { Notifier(app) }
    val database by lazy { SecureDatabase(app, vault) }
    val repository by lazy {
        TuIoRepository(database, identity, attachments).also { r -> r.defaultTimer = { defaultTimer.value.takeIf { it > 0 } } }
    }
    val backup by lazy { com.example.tuio.data.BackupManager(app, database, vault, attachments) }
    val tor by lazy { TorRuntime(app) }
    /** In carica e in Wi-Fi: il telefono fa da nodo per i propri gruppi (se l'utente non l'ha spento). */
    val hub by lazy { com.example.tuio.net.HubMonitor(app, groupHub, appScope) }
    val connections by lazy {
        ConnectionManager(app, repository, identity, attachments, tor, notifier, appScope, ::autoDownload, hub).also { cm ->
            // Le chiamate viaggiano sui collegamenti del gestore delle connessioni.
            cm.calls = com.example.tuio.net.CallManager(app, repository, notifier, appScope)
                .also { it.transport = cm.callTransport }
        }
    }
    /** Chiamate vocali (sperimentali). */
    val calls: com.example.tuio.net.CallManager get() = connections.calls!!
    /** Contenuto condiviso da un'altra app, in attesa che l'utente scelga la chat (solo in memoria). */
    val pendingShare = kotlinx.coroutines.flow.MutableStateFlow<SharePayload?>(null)
    val chatActions by lazy { com.example.tuio.ui.components.ChatActions(repository, connections, appScope).also { it.wallpapers = wallpapers } }
    /** "Rispondi in privato": testo da mettere nel campo di scrittura della chat che si apre (solo in memoria). */
    val pendingDraft = kotlinx.coroutines.flow.MutableStateFlow<Pair<Long, String>?>(null)
    /** Sfondi delle chat (solo su questo telefono). */
    val wallpapers by lazy { com.example.tuio.data.WallpaperStore(settings, attachments, repository) }
}
