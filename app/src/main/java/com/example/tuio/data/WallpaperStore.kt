package com.example.tuio.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.UUID

/** Dove si applica uno sfondo. */
sealed interface WallSlot {
    /** Una sola chat. */
    data class Chat(val contactId: Long) : WallSlot
    /** Tutte le chat (quelle senza uno sfondo loro). */
    data object AllChats : WallSlot
    /** L'elenco delle chat (schermata principale). */
    data object Home : WallSlot
}

/** Cosa si è scelto. */
sealed interface WallChoice {
    data class Preset(val id: String) : WallChoice
    data object Plain : WallChoice
    data class FromUri(val uri: Uri) : WallChoice
    data class FromMessage(val messageId: Long) : WallChoice
    /** Solo per una chat: torna a usare lo sfondo di tutte le chat. */
    data object SameAsOthers : WallChoice
}

/**
 * Sfondi: delle singole chat, di tutte le chat e dell'elenco chat.
 * Le immagini scelte dall'utente (dal telefono o da Kumo) sono copiate ridotte e cifrate
 * nell'archivio di Kumo; l'originale non viene toccato. Tutto resta solo su questo telefono.
 */
class WallpaperStore(
    private val settings: SettingsStore,
    private val attachments: AttachmentStore,
    private val repo: TuIoRepository,
) {
    /**
     * Applica [choice] a [slot]. Con [alsoClearChats] (\"tutte le chat\" scelto dentro una chat) le
     * chat che avevano uno sfondo loro tornano a usare quello comune. false = immagine non leggibile.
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
        // L'immagine precedente non serve più: cancellata dall'archivio.
        if (old != null && old != spec) deleteImage(old)
        true
    }

    /** Chat eliminata: il suo sfondo (e l'eventuale immagine) non serve più. */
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
