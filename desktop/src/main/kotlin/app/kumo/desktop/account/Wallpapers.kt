package app.kumo.desktop.account

import app.kumo.desktop.peer.PeerStore
import java.awt.image.BufferedImage

/**
 * Wallpapers of the desktop account, as on the phone (WallpaperStore): one per chat, one for all
 * chats (those without their own) and one for the chat list. Kept only on this computer, never
 * sent. Spec: "" = solid color, "p:<id>" = one of Kumo's, "i:<ref>:<key>" = an image the user
 * chose, downscaled, re-encoded and encrypted in the attachment store like any file.
 */
object Wallpapers {
    /** Kumo's wallpapers, the same images as the phone (copied from the app at build time). */
    enum class Preset(val id: String, val label: String, val n: Int) {
        MIDNIGHT("midnight", "Notte profonda", 1),
        CYBER_WAVE("cyber", "Onda cyber", 2),
        SUNSET("sunset", "Tramonto", 3),
        FRESH("fresh", "Sogno fresco", 4),
        BLUE_WAVES("bluewaves", "Onde scure", 5);

        fun resource(landscape: Boolean) = "wallpapers/wall_${n}_${if (landscape) "o" else "v"}.webp"
        val thumb get() = "wallpapers/wall_${n}_t.webp"

        companion object { fun of(id: String) = entries.firstOrNull { it.id == id } }
    }

    sealed interface Slot {
        data class Chat(val contactId: Long) : Slot
        data object AllChats : Slot
        data object Home : Slot
    }

    sealed interface Choice {
        data class Of(val preset: Preset) : Choice
        data object Plain : Choice
        data class Image(val image: BufferedImage) : Choice
        /** A single chat only: back to the all-chats wallpaper. */
        data object SameAsOthers : Choice
    }

    /** An image wallpaper, decoded from the encrypted store. */
    class Img(val ref: String, val key: ByteArray)

    private const val SOURCE_PX = 2400

    private fun key(slot: Slot) = when (slot) {
        is Slot.Chat -> "wall_chat_${slot.contactId}"
        Slot.AllChats -> "wall_all"
        Slot.Home -> "wall_home"
    }

    /** The spec set for [slot] (a chat: null = uses the all-chats one). */
    fun spec(store: PeerStore, slot: Slot): String? = store.localSetting(key(slot)) ?: if (slot is Slot.Chat) null else ""

    /** What a chat shows: its own wallpaper, else the one of all chats. */
    fun forChat(store: PeerStore, contactId: Long): String = spec(store, Slot.Chat(contactId)) ?: spec(store, Slot.AllChats).orEmpty()

    fun image(spec: String): Img? {
        if (!spec.startsWith("i:")) return null
        val parts = spec.split(':')
        if (parts.size != 3) return null
        return runCatching { Img(parts[1], java.util.HexFormat.of().parseHex(parts[2])) }.getOrNull()
    }

    /**
     * Applies [choice] to [slot]. With [alsoClearChats] (all chats, chosen from inside a chat) the
     * chats with their own wallpaper go back to the shared one. Images no longer used are deleted.
     */
    fun apply(store: PeerStore, slot: Slot, choice: Choice, alsoClearChats: Boolean = false) {
        val spec: String? = when (choice) {
            is Choice.Of -> "p:${choice.preset.id}"
            Choice.Plain -> ""
            Choice.SameAsOthers -> if (slot is Slot.Chat) null else ""
            is Choice.Image -> saveImage(store, choice.image)
        }
        val old = buildList {
            store.localSetting(key(slot))?.let(::add)
            if (alsoClearChats) addAll(store.localSettings("wall_chat_").values)
        }
        val changes = linkedMapOf<String, String?>()
        if (alsoClearChats) store.localSettings("wall_chat_").keys.forEach { changes[it] = null }
        changes[key(slot)] = spec
        store.putLocalSettings(changes)
        old.filter { it != spec }.mapNotNull(::image).forEach { store.files.delete(it.ref) }
    }

    private fun saveImage(store: PeerStore, img: BufferedImage): String {
        val jpeg = AccountFiles.toJpeg(scaleTo(img, SOURCE_PX))
        val sealed = store.files.newSealed()
        try {
            store.files.openOutput(sealed).use { it.write(jpeg) }
            store.files.commit(sealed.ref)
        } catch (e: Exception) {
            store.files.discard(sealed.ref)
            throw e
        }
        return "i:${sealed.ref}:${java.util.HexFormat.of().formatHex(sealed.key)}"
    }

    /** The plaintext JPEG of an image wallpaper (Kumo encoded it itself). */
    fun readImage(store: PeerStore, img: Img): ByteArray? =
        runCatching { store.files.openInput(img.ref, img.key).use { it.readNBytes(32 shl 20) } }.getOrNull()

    private fun scaleTo(img: BufferedImage, max: Int): BufferedImage {
        val s = minOf(1.0, max.toDouble() / maxOf(img.width, img.height))
        if (s >= 1.0) return img
        val w = maxOf(1, (img.width * s).toInt()); val h = maxOf(1, (img.height * s).toInt())
        return BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { out ->
            out.createGraphics().apply {
                setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                drawImage(img, 0, 0, w, h, null); dispose()
            }
        }
    }
}
