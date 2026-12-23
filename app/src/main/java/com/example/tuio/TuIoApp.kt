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
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

class TuIoApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // Isolated image-decoding process (DecoderService): no data, no network, no file access.
        // Nothing must be initialized. NB: the isolated process name is
        // "app.kumo.messenger:decoder:<service class>" (it does not end with ":decoder"):
        // we use Android's dedicated check, plus the name as a fallback.
        if (android.os.Process.isIsolated() || getProcessName().contains(":decoder")) return
        container = AppContainer(this)
        // Error log: no personal data, encrypted on the phone, sent only if the user chooses.
        // Never let it block app startup.
        runCatching { com.example.tuio.diag.CrashLog.install(container.vault) }
        // Plaintext copies opened with other apps don't survive a restart.
        container.attachments.clearViewCache()
        // Half-finished downscaled photos/videos (app closed during preparation).
        com.example.tuio.media.MediaCompressor.clearTemp(this)
    }
}

/** Text and/or files shared from another app ("Share → Kumo"). */
class SharePayload(val text: String?, val uris: List<android.net.Uri>)

/** App dependencies (manual DI). Heavy objects are created only on first use. */
class AppContainer(app: Application) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val vault by lazy { KeyVault(app) }
    val identity by lazy { IdentityManager(vault) }
    val settings = SettingsStore(app)
    val appLock = AppLock(settings, com.example.tuio.security.KumoPin(vault), appScope).also { lock ->
        // Anti-coercion PIN set to "erase everything": keys and files first (instant, unrecoverable),
        // then all of the app's data; Android closes Kumo, which reopens as newly installed.
        lock.onWipe = {
            runCatching { vault.wipe() }
            runCatching { attachments.wipeAll() }
            app.getSystemService(android.app.ActivityManager::class.java)?.clearApplicationUserData()
        }
    }
    val readReceipts: StateFlow<Boolean> = settings.readReceipts.stateIn(appScope, SharingStarted.Eagerly, true)
    /** Message text in notifications (off by default). */
    val notificationPreview: StateFlow<Boolean> = settings.notificationPreview.stateIn(appScope, SharingStarted.Eagerly, false)
    val autoDownloadImages: StateFlow<Boolean> = settings.autoDownloadImages.stateIn(appScope, SharingStarted.Eagerly, true)
    val autoDownloadVideos: StateFlow<Boolean> = settings.autoDownloadVideos.stateIn(appScope, SharingStarted.Eagerly, true)
    val warnLinks: StateFlow<Boolean> = settings.warnLinks.stateIn(appScope, SharingStarted.Eagerly, true)
    val warnOpenExternal: StateFlow<Boolean> = settings.warnOpenExternal.stateIn(appScope, SharingStarted.Eagerly, true)
    val groupHub: StateFlow<Boolean> = settings.groupHub.stateIn(appScope, SharingStarted.Eagerly, true)
    /** Photos and videos sent in original quality (false = downscaled, much faster over Tor). */
    val sendHd: StateFlow<Boolean> = settings.sendHd.stateIn(appScope, SharingStarted.Eagerly, false)

    /** Download a file of this type right away? Images and videos per the settings, everything else yes. */
    fun autoDownload(mime: String?): Boolean = when {
        mime?.startsWith("image/") == true -> autoDownloadImages.value
        mime?.startsWith("video/") == true -> autoDownloadVideos.value
        else -> true
    }
    val attachments = AttachmentStore(app, requireKeystore = { vault.usesKeystore })
    val notifier by lazy {
        Notifier(app).also { n ->
            n.showPreview = { notificationPreview.value }
            // Empty Kumo (anti-coercion PIN) on screen: no notifications, no ringing calls.
            n.silenced = { appLock.decoy.value }
        }
    }
    val database by lazy { SecureDatabase(app, vault) }
    val repository by lazy { TuIoRepository(database, identity, attachments) }
    val backup by lazy { com.example.tuio.data.BackupManager(app, database, vault, attachments) }
    val tor by lazy { TorRuntime(app) }
    /** HTTPS through Tor only (map tiles and place search for shared locations). */
    val torHttp by lazy { com.example.tuio.net.TorHttp(tor) }
    val geocoder by lazy { com.example.tuio.net.Geocoder(torHttp) }
    /** While charging on Wi-Fi: the phone acts as a node for its groups (unless the user turned it off). */
    val hub by lazy { com.example.tuio.net.HubMonitor(app, groupHub, appScope) }
    val connections: ConnectionManager by lazy {
        ConnectionManager(app, repository, identity, attachments, tor, notifier, appScope, ::autoDownload, hub).also { cm ->
            // Calls travel over the connection manager's links.
            cm.calls = com.example.tuio.net.CallManager(app, repository, notifier, appScope)
                .also { it.transport = cm.callTransport }
            cm.devices = deviceLinks
            notifier.linked = deviceLinks::notifyComputers
        }
    }
    /** Computers linked to this phone (Kumo desktop). */
    val deviceLinks by lazy {
        com.example.tuio.net.DeviceLinks(
            app, com.example.tuio.data.LinkedDeviceStore(database), identity, tor, repository, attachments,
            decoy = appLock.decoy, readReceipts = { readReceipts.value }, online = { connections.connected },
            disconnect = { connections.disconnect(it) },
            autoDownload = ::autoDownload,
            deleteChat = { chatActions.delete(it) },
        )
    }
    /** Voice calls (experimental). */
    val calls: com.example.tuio.net.CallManager get() = connections.calls!!
    /** Content shared from another app, waiting for the user to pick the chat (in memory only). */
    val pendingShare = kotlinx.coroutines.flow.MutableStateFlow<SharePayload?>(null)
    val chatActions by lazy { com.example.tuio.ui.components.ChatActions(repository, connections, appScope).also { it.wallpapers = wallpapers } }
    /** "Reply privately": text to put in the input field of the chat being opened (in memory only). */
    val pendingDraft = kotlinx.coroutines.flow.MutableStateFlow<Pair<Long, String>?>(null)
    init {
        // Hidden chats need the Kumo PIN to be seen: without a PIN (e.g. after restoring a backup,
        // which never contains it) they go back to the list instead of staying unreachable.
        appScope.launch(Dispatchers.IO) {
            if (!appLock.pin.isSet.value && runCatching { identity.hasIdentity }.getOrDefault(false)) {
                runCatching { repository.unhideAllChats() }
            }
        }
    }

    /** Chat wallpapers (on this phone only). */
    val wallpapers by lazy { com.example.tuio.data.WallpaperStore(settings, attachments, repository) }
}
