package com.example.tuio.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.UUID

/** Where a wallpaper is applied. */
sealed interface WallSlot {
    /** A single chat. */
    data class Chat(val contactId: Long) : WallSlot
    /** All chats (those without their own wallpaper). */
    data object AllChats : WallSlot
    /** The chat list (home screen). */
    data object Home : WallSlot
}

/** What was chosen. */
sealed interface WallChoice {
    data class Preset(val id: String) : WallChoice
    data object Plain : WallChoice
    data class FromUri(val uri: Uri) : WallChoice
    data class FromMessage(val messageId: Long) : WallChoice
    /** For a single chat only: go back to using the all-chats wallpaper. */
    data object SameAsOthers : WallChoice
}

/**
 * Wallpapers: for individual chats, for all chats and for the chat list.
 * Images chosen by the user (from the phone or from Kumo) are copied, downscaled and encrypted,
 * into Kumo's store; the original is not touched. Everything stays on this phone only.
 */
class WallpaperStore(
    private val settings: SettingsStore,
    private val attachments: AttachmentStore,
    private val repo: TuIoRepository,
) {
    /**
     * Applies [choice] to [slot]. With [alsoClearChats] ("all chats" chosen from inside a chat) the
     * chats that had their own wallpaper go back to the shared one. false = unreadable image.
     */
    suspend fun apply(slot: WallSlot, choice: WallChoice, alsoClearChats: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val spec = when (choice) {
            is WallChoice.Preset -> "p:${choice.id}"
            WallChoice.Plain -> ""
            WallChoice.SameAsOthers -> null
            is WallChoice.FromUri -> saveImage(slot, attachments.decodeUri(choice.uri, SOURCE_PX)) ?: return@withContext false
            is WallChoice.FromMessage -> {
                val m = repo.loadMessage(choice.messageId) ?: return@withContext false
                saveImage(slot, attachments.thumbnail(m.storageKey, SOURCE_PX)) ?: return@withContext false
            }
        }
        if (alsoClearChats) settings.clearChatWallpapers().forEach(::deleteImage)
        val old = current(slot)
        when (slot) {
            is WallSlot.Chat -> settings.setChatWallpaper(slot.contactId, spec)
            WallSlot.AllChats -> settings.setWallpaper(spec.orEmpty())
            WallSlot.Home -> settings.setHomeWallpaper(spec.orEmpty())
        }
        // The previous image is no longer needed: deleted from the store.
        if (old != null && old != spec) deleteImage(old)
        true
    }

    /** Chat deleted: its wallpaper (and any image) is no longer needed. */
    suspend fun forget(contactId: Long) = apply(WallSlot.Chat(contactId), WallChoice.SameAsOthers)

    private suspend fun current(slot: WallSlot): String? = when (slot) {
        is WallSlot.Chat -> settings.chatWallpaper(slot.contactId).first()
        WallSlot.AllChats -> settings.wallpaper.first()
        WallSlot.Home -> settings.homeWallpaper.first()
    }

    private fun saveImage(slot: WallSlot, bmp: android.graphics.Bitmap?): String? {
        bmp ?: return null
        val tag = when (slot) {
            is WallSlot.Chat -> slot.contactId.toString()
            WallSlot.AllChats -> "all"
            WallSlot.Home -> "home"
        }
        val key = "wall_${tag}_" + UUID.randomUUID().toString().replace("-", "").take(12)
        return if (runCatching { attachments.saveWallpaper(key, bmp) }.isSuccess) "i:$key" else null
    }

    private fun deleteImage(spec: String) {
        if (spec.startsWith("i:")) runCatching { attachments.delete(spec.removePrefix("i:")) }
    }

    private companion object {
        const val SOURCE_PX = 2400
    }
}
