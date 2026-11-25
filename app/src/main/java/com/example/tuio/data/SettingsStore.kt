package com.example.tuio.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settings by preferencesDataStore(name = "settings")

/** Preferenze NON sensibili (nessun dato personale o segreto qui dentro). */
class SettingsStore(private val context: Context) {

    val onboardingDone: Flow<Boolean> = context.settings.data.map { it[ONBOARDING_DONE] ?: false }

    /** Condizioni d'uso viste e accettate al primo avvio (ne resta l'ora, solo su questo telefono). */
    val termsAccepted: Flow<Boolean> = context.settings.data.map { (it[TERMS_ACCEPTED_AT] ?: 0L) > 0L }
    val appLockEnabled: Flow<Boolean> = context.settings.data.map { it[APP_LOCK] ?: false }
    val notificationsAsked: Flow<Boolean> = context.settings.data.map { it[NOTIF_ASKED] ?: false }

    /** Conferme di lettura (doppia spunta): attive di default, disattivabili per privacy. */
    val readReceipts: Flow<Boolean> = context.settings.data.map { it[READ_RECEIPTS] ?: true }

    /**
     * Testo dei messaggi nelle notifiche: spento di default (solo "Nuovo messaggio"). Acceso, il
     * testo esce dalla protezione di Kumo (lo vedono Android e le app con accesso alle notifiche).
     */
    val notificationPreview: Flow<Boolean> = context.settings.data.map { it[NOTIF_PREVIEW] ?: false }

    /** Download automatico di immagini e video ricevuti (se spenti, si chiede prima di scaricare). */
    val autoDownloadImages: Flow<Boolean> = context.settings.data.map { it[AUTO_IMAGES] ?: true }
    val autoDownloadVideos: Flow<Boolean> = context.settings.data.map { it[AUTO_VIDEOS] ?: true }

    /** L'utente ha confermato di aver escluso Kumo dal risparmio energetico del produttore del telefono. */
    val backgroundMakerDone: Flow<Boolean> = context.settings.data.map { it[BG_MAKER_DONE] ?: false }

    /** Velocità dei vocali scelta l'ultima volta (1x, 1.5x o 2x): resta finché non la si cambia. */
    val voiceSpeed: Flow<Float> = context.settings.data.map { it[VOICE_SPEED] ?: 1f }

    /** Foto e video inviati in qualità originale (lenta su Tor) invece che ridotti. */
    val sendHd: Flow<Boolean> = context.settings.data.map { it[SEND_HD] ?: false }

    /** Avviso prima di aprire un link nel browser (disattivabile con "Non mostrare più"). */
    val warnLinks: Flow<Boolean> = context.settings.data.map { it[WARN_LINKS] ?: true }

    /**
     * In carica e in Wi-Fi, il telefono fa da "nodo" per i propri gruppi: diffonde i messaggi a tutti
     * i membri e li tiene pronti per chi torna online. Attivo di default, disattivabile.
     */
    val groupHub: Flow<Boolean> = context.settings.data.map { it[GROUP_HUB] ?: true }

    /** Avviso prima di aprire un file con un'altra app (copia temporanea non cifrata). */
    val warnOpenExternal: Flow<Boolean> = context.settings.data.map { it[WARN_OPEN] ?: true }

    /** Posizione dell'ultimo backup creato (solo l'indirizzo del file, nessun dato): serve a
     *  cancellarlo quando se ne crea uno nuovo, così ne esiste sempre al massimo uno. */
    val lastBackupUri: Flow<String?> = context.settings.data.map { it[LAST_BACKUP] }

    /**
     * Sfondo delle chat: "" = tinta unita, "p:<nome>" = uno dei nostri, "i:<chiave>" = immagine
     * scelta dall'utente (il file è cifrato nell'archivio di Kumo; qui c'è solo la chiave).
     */
    val wallpaper: Flow<String> = context.settings.data.map { it[WALLPAPER] ?: "" }

    /** Sfondo scelto per una chat (null = come tutte le altre). */
    fun chatWallpaper(contactId: Long): Flow<String?> = context.settings.data.map { it[chatWallKey(contactId)] }

    suspend fun setWallpaper(spec: String) = context.settings.edit { it[WALLPAPER] = spec }
    suspend fun setChatWallpaper(contactId: Long, spec: String?) = context.settings.edit {
        if (spec == null) it.remove(chatWallKey(contactId)) else it[chatWallKey(contactId)] = spec
    }

    /** Sfondo dell'elenco delle chat (schermata principale), stesso formato. */
    val homeWallpaper: Flow<String> = context.settings.data.map { it[HOME_WALLPAPER] ?: "" }
    suspend fun setHomeWallpaper(spec: String) = context.settings.edit { it[HOME_WALLPAPER] = spec }

    /**
     * "Applica a tutte le chat": toglie gli sfondi scelti per le singole chat. Restituisce quelli
     * tolti (per cancellare le eventuali immagini).
     */
    suspend fun clearChatWallpapers(): List<String> {
        val removed = mutableListOf<String>()
        context.settings.edit { prefs ->
            prefs.asMap().keys.filter { it.name.startsWith("wallpaper_") && it.name != HOME_WALLPAPER.name }.forEach { key ->
                (prefs[key] as? String)?.let(removed::add)
                @Suppress("UNCHECKED_CAST")
                prefs.remove(key as androidx.datastore.preferences.core.Preferences.Key<String>)
            }
        }
        return removed
    }

    suspend fun setOnboardingDone() = context.settings.edit { it[ONBOARDING_DONE] = true }
    suspend fun setTermsAccepted() = context.settings.edit { it[TERMS_ACCEPTED_AT] = System.currentTimeMillis() }
    suspend fun setAppLock(enabled: Boolean) = context.settings.edit { it[APP_LOCK] = enabled }
    suspend fun setNotificationsAsked() = context.settings.edit { it[NOTIF_ASKED] = true }
    suspend fun setReadReceipts(enabled: Boolean) = context.settings.edit { it[READ_RECEIPTS] = enabled }
    suspend fun setNotificationPreview(enabled: Boolean) = context.settings.edit { it[NOTIF_PREVIEW] = enabled }
    suspend fun setAutoDownloadImages(enabled: Boolean) = context.settings.edit { it[AUTO_IMAGES] = enabled }
    suspend fun setAutoDownloadVideos(enabled: Boolean) = context.settings.edit { it[AUTO_VIDEOS] = enabled }
    suspend fun setWarnLinks(enabled: Boolean) = context.settings.edit { it[WARN_LINKS] = enabled }
    suspend fun setVoiceSpeed(speed: Float) = context.settings.edit { it[VOICE_SPEED] = speed }
    suspend fun setSendHd(enabled: Boolean) = context.settings.edit { it[SEND_HD] = enabled }
    suspend fun setBackgroundMakerDone(done: Boolean) = context.settings.edit { it[BG_MAKER_DONE] = done }
    suspend fun setGroupHub(enabled: Boolean) = context.settings.edit { it[GROUP_HUB] = enabled }
    suspend fun setWarnOpenExternal(enabled: Boolean) = context.settings.edit { it[WARN_OPEN] = enabled }
    suspend fun setLastBackupUri(uri: String?) = context.settings.edit {
        if (uri == null) it.remove(LAST_BACKUP) else it[LAST_BACKUP] = uri
    }

    private companion object {
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val TERMS_ACCEPTED_AT = androidx.datastore.preferences.core.longPreferencesKey("terms_accepted_at")
        val APP_LOCK = booleanPreferencesKey("app_lock")
        val NOTIF_ASKED = booleanPreferencesKey("notifications_asked")
        val READ_RECEIPTS = booleanPreferencesKey("read_receipts")
        val NOTIF_PREVIEW = booleanPreferencesKey("notification_preview")
        val AUTO_IMAGES = booleanPreferencesKey("auto_download_images")
        val AUTO_VIDEOS = booleanPreferencesKey("auto_download_videos")
        val LAST_BACKUP = androidx.datastore.preferences.core.stringPreferencesKey("last_backup_uri")
        val WARN_LINKS = booleanPreferencesKey("warn_links")
        val WARN_OPEN = booleanPreferencesKey("warn_open_external")
        val GROUP_HUB = booleanPreferencesKey("group_hub")
        val VOICE_SPEED = androidx.datastore.preferences.core.floatPreferencesKey("voice_speed")
        val BG_MAKER_DONE = booleanPreferencesKey("background_maker_done")
        val SEND_HD = booleanPreferencesKey("send_hd")
        val WALLPAPER = androidx.datastore.preferences.core.stringPreferencesKey("wallpaper")
        val HOME_WALLPAPER = androidx.datastore.preferences.core.stringPreferencesKey("wallpaper_home")
        fun chatWallKey(id: Long) = androidx.datastore.preferences.core.stringPreferencesKey("wallpaper_$id")
    }
}
