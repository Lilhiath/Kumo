package com.example.tuio.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import java.io.ByteArrayOutputStream

/**
 * SOLO BUILD DI DEBUG: contatti e chat di fantasia per fare gli screenshot di Google Play senza
 * un secondo telefono. Nessun dato reale; i contatti demo non vengono mai contattati (chiavi
 * casuali, nessun messaggio in coda).
 */
internal object DemoData {

    class Msg(
        val outgoing: Boolean,
        val minutesAgo: Int,
        val text: String? = null,
        val photo: Int? = null,          // indice di [photo]
        val fileName: String? = null,    // documento
        val state: MessageState = if (outgoing) MessageState.READ else MessageState.RECEIVED,
        val unread: Boolean = false,
        val myReaction: String? = null,
        val theirReaction: String? = null,
    )

    class Chat(
        val name: String,
        val mode: ConnectionMode,
        val verification: VerificationMethod,
        val status: ContactStatus = ContactStatus.ACTIVE,
        val lastSeenMinutesAgo: Int? = 3,
        val messages: List<Msg>,
    )

    fun chats(italian: Boolean): List<Chat> = if (italian) listOf(
        Chat("Anna", ConnectionMode.FAST, VerificationMethod.QR_IN_PERSON, messages = listOf(
            Msg(false, 95, "Ciao! Com’è andato il weekend al mare? 🌊"),
            Msg(true, 90, "Benissimo! Guarda che tramonto 😍"),
            Msg(true, 89, photo = 0, theirReaction = "❤️"),
            Msg(false, 80, "Che meraviglia! Mandami anche quella delle montagne"),
            Msg(true, 78, photo = 1, theirReaction = "😮"),
            Msg(true, 20, "Intanto ho installato Kumo anche sul tablet: kumo-messenger.netlify.app"),
            Msg(false, 6, "Perfetto, ci vediamo sabato allora!", myReaction = "👍"),
            Msg(true, 4, "A sabato 👋", state = MessageState.DELIVERED),
        )),
        Chat("Giulia", ConnectionMode.FAST, VerificationMethod.SAFETY_CODE, lastSeenMinutesAgo = 1, messages = listOf(
            Msg(true, 300, "Domani pranzo insieme?"),
            Msg(false, 12, "Sì! Ti mando l’indirizzo del ristorante", unread = true),
            Msg(false, 11, "📍 Via Roma 12, alle 13:00", unread = true),
        )),
        Chat("Marco", ConnectionMode.HIDDEN, VerificationMethod.SAFETY_CODE, lastSeenMinutesAgo = 140, messages = listOf(
            Msg(false, 1500, "Mi giri il preventivo quando puoi?"),
            Msg(true, 1460, fileName = "Preventivo_cucina.pdf"),
            Msg(false, 1450, "Ricevuto, grazie! Lo guardo stasera", myReaction = "🙏"),
        )),
        Chat("Luca", ConnectionMode.FAST, VerificationMethod.NONE, status = ContactStatus.INVITED, lastSeenMinutesAgo = null, messages = emptyList()),
    ) else listOf(
        Chat("Anna", ConnectionMode.FAST, VerificationMethod.QR_IN_PERSON, messages = listOf(
            Msg(false, 95, "Hi! How was the weekend at the sea? 🌊"),
            Msg(true, 90, "Amazing! Look at this sunset 😍"),
            Msg(true, 89, photo = 0, theirReaction = "❤️"),
            Msg(false, 80, "Wonderful! Send me the mountain one too"),
            Msg(true, 78, photo = 1, theirReaction = "😮"),
            Msg(true, 20, "I installed Kumo on my tablet too: kumo-messenger.netlify.app"),
            Msg(false, 6, "Great, see you on Saturday then!", myReaction = "👍"),
            Msg(true, 4, "See you Saturday 👋", state = MessageState.DELIVERED),
        )),
        Chat("Emma", ConnectionMode.FAST, VerificationMethod.SAFETY_CODE, lastSeenMinutesAgo = 1, messages = listOf(
            Msg(true, 300, "Lunch together tomorrow?"),
            Msg(false, 12, "Yes! I'll send you the restaurant address", unread = true),
            Msg(false, 11, "📍 12 Rose Street, at 1 pm", unread = true),
        )),
        Chat("Mark", ConnectionMode.HIDDEN, VerificationMethod.SAFETY_CODE, lastSeenMinutesAgo = 140, messages = listOf(
            Msg(false, 1500, "Can you send me the quote when you have a minute?"),
            Msg(true, 1460, fileName = "Kitchen_quote.pdf"),
            Msg(false, 1450, "Got it, thanks! I'll look at it tonight", myReaction = "🙏"),
        )),
        Chat("Luke", ConnectionMode.FAST, VerificationMethod.NONE, status = ContactStatus.INVITED, lastSeenMinutesAgo = null, messages = emptyList()),
    )

    /** Foto di fantasia disegnate al volo: 0 = tramonto sul mare, 1 = montagne all'alba. */
    fun photo(index: Int): ByteArray {
        val w = 1200
        val h = 900
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        if (index == 0) {
            p.shader = LinearGradient(0f, 0f, 0f, h * 0.62f, intArrayOf(0xFF2B1B5A.toInt(), 0xFFE0607E.toInt(), 0xFFFFB86B.toInt()), null, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w.toFloat(), h * 0.62f, p)
            p.shader = RadialGradient(w * 0.5f, h * 0.6f, 150f, intArrayOf(0xFFFFF3C4.toInt(), 0x00FFB86B), null, Shader.TileMode.CLAMP)
            c.drawCircle(w * 0.5f, h * 0.6f, 150f, p)
            p.shader = LinearGradient(0f, h * 0.62f, 0f, h.toFloat(), intArrayOf(0xFF3A2C6E.toInt(), 0xFF0E1638.toInt()), null, Shader.TileMode.CLAMP)
            c.drawRect(0f, h * 0.62f, w.toFloat(), h.toFloat(), p)
            p.shader = null
            p.color = 0x88FFD9A0.toInt()
            for (i in 0 until 9) {
                val y = h * 0.65f + i * 26f
                val half = 120f - i * 11f
                c.drawRect(w * 0.5f - half, y, w * 0.5f + half, y + 6f, p)
            }
        } else {
            p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), intArrayOf(0xFF7FB7E8.toInt(), 0xFFF6D8B8.toInt()), null, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
            p.shader = null
            fun mountain(color: Int, base: Float, peaks: List<Pair<Float, Float>>) {
                p.color = color
                val path = Path().apply {
                    moveTo(0f, h.toFloat())
                    lineTo(0f, base)
                    peaks.forEach { (x, y) -> lineTo(x, y) }
                    lineTo(w.toFloat(), base)
                    lineTo(w.toFloat(), h.toFloat())
                    close()
                }
                c.drawPath(path, p)
            }
            mountain(0xFF8E9CC4.toInt(), 520f, listOf(220f to 300f, 420f to 430f, 640f to 230f, 900f to 420f, 1100f to 330f))
            mountain(0xFF55618F.toInt(), 640f, listOf(150f to 470f, 380f to 600f, 600f to 420f, 820f to 580f, 1050f to 460f))
            mountain(0xFF2C3560.toInt(), 760f, listOf(260f to 640f, 520f to 740f, 780f to 620f, 1000f to 720f))
            p.color = Color.WHITE
            val snow = Path().apply { moveTo(640f, 230f); lineTo(600f, 290f); lineTo(640f, 275f); lineTo(680f, 290f); close() }
            c.drawPath(snow, p)
        }
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
            bmp.recycle()
            out.toByteArray()
        }
    }

    /** Documento di fantasia (solo per mostrarne nome e dimensione in chat). */
    fun document(): ByteArray = ("%PDF-1.4\n% Kumo demo\n" + "x".repeat(180_000)).toByteArray()
}
