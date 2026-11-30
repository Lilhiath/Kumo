package com.example.tuio.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settings by preferencesDataStore(name = "settings")

/** NON-sensitive preferences (no personal data or secrets in here). */
class SettingsStore(private val context: Context) {

    val onboardingDone: Flow<Boolean> = context.settings.data.map { it[ONBOARDING_DONE] ?: false }

    /** Terms of use seen and accepted at first launch (only the time is kept, on this phone only). */
    val termsAccepted: Flow<Boolean> = context.settings.data.map { (it[TERMS_ACCEPTED_AT] ?: 0L) > 0L }
    val appLockEnabled: Flow<Boolean> = context.settings.data.map { it[APP_LOCK] ?: false }
    val notificationsAsked: Flow<Boolean> = context.settings.data.map { it[NOTIF_ASKED] ?: false }

    /** Read receipts (double tick): on by default, can be turned off for privacy. */
    val readReceipts: Flow<Boolean> = context.settings.data.map { it[READ_RECEIPTS] ?: true }

    /**
     * Message text in notifications: off by default (only "New message"). When on, the text leaves
     * Kumo's protection (Android and apps with notification access can see it).
     */
    val notificationPreview: Flow<Boolean> = context.settings.data.map { it[NOTIF_PREVIEW] ?: false }

    /** Auto-download of received images and videos (when off, the user is asked before downloading). */
    val autoDownloadImages: Flow<Boolean> = context.settings.data.map { it[AUTO_IMAGES] ?: true }
    val autoDownloadVideos: Flow<Boolean> = context.settings.data.map { it[AUTO_VIDEOS] ?: true }

    /** The user confirmed they excluded Kumo from the phone maker's battery saver. */
    val backgroundMakerDone: Flow<Boolean> = context.settings.data.map { it[BG_MAKER_DONE] ?: false }

    /** Voice message speed chosen last time (1x, 1.5x or 2x): kept until changed. */
    val voiceSpeed: Flow<Float> = context.settings.data.map { it[VOICE_SPEED] ?: 1f }

    /** Photos and videos sent in original quality (slow over Tor) instead of downscaled. */
    val sendHd: Flow<Boolean> = context.settings.data.map { it[SEND_HD] ?: false }

    /** Warning before opening a link in the browser (can be turned off with "Don't show again"). */
    val warnLinks: Flow<Boolean> = context.settings.data.map { it[WARN_LINKS] ?: true }

    /**
     * While charging on Wi-Fi, the phone acts as a "node" for its groups: it spreads messages to all
     * members and keeps them ready for whoever comes back online. On by default, can be turned off.
     */
    val groupHub: Flow<Boolean> = context.settings.data.map { it[GROUP_HUB] ?: true }

    /** Warning before opening a file with another app (temporary unencrypted copy). */
    val warnOpenExternal: Flow<Boolean> = context.settings.data.map { it[WARN_OPEN] ?: true }

    /** Location of the last backup created (only the file address, no data): used to delete it
     *  when a new one is created, so there is never more than one. */
    val lastBackupUri: Flow<String?> = context.settings.data.map { it[LAST_BACKUP] }

    /**
     * Chat wallpaper: "" = solid color, "p:<name>" = one of ours, "i:<key>" = image chosen by the
     * user (the file is encrypted in Kumo's store; only the key is stored here).
     */
    val wallpaper: Flow<String> = context.settings.data.map { it[WALLPAPER] ?: "" }

    /** Wallpaper chosen for one chat (null = same as all the others). */
    fun chatWallpaper(contactId: Long): Flow<String?> = context.settings.data.map { it[chatWallKey(contactId)] }

    suspend fun setWallpaper(spec: String) = context.settings.edit { it[WALLPAPER] = spec }
    suspend fun setChatWallpaper(contactId: Long, spec: String?) = context.settings.edit {
        if (spec == null) it.remove(chatWallKey(contactId)) else it[chatWallKey(contactId)] = spec
    }

    /** Wallpaper of the chat list (home screen), same format. */
    val homeWallpaper: Flow<String> = context.settings.data.map { it[HOME_WALLPAPER] ?: "" }
    suspend fun setHomeWallpaper(spec: String) = context.settings.edit { it[HOME_WALLPAPER] = spec }

    /**
     * "Apply to all chats": removes the wallpapers chosen for individual chats. Returns the removed
     * ones (to delete any images).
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
