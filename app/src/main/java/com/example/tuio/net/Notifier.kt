package com.example.tuio.net

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.tuio.MainActivity
import com.example.tuio.R
import com.example.tuio.data.Contact
import com.example.tuio.data.Message
import com.example.tuio.data.MessageKind
import com.example.tuio.data.MessageState
import com.example.tuio.ui.settings.AppLanguage
import android.media.AudioAttributes
import android.media.RingtoneManager

/**
 * Notifiche, pensate per disturbare il meno possibile:
 * - Servizio: Android esige una notifica per il servizio che tiene Kumo sempre raggiungibile e
 *   NON permette alle app di nasconderla (un canale creato già spento viene riacceso dal sistema).
 *   Può farlo solo l'utente: il canale è a importanza minima e l'app guida l'utente a spegnerlo
 *   una volta sola (vedi [serviceNotificationVisible]); dopo, il servizio gira senza notifica.
 * - Messaggi: una sola notifica per contatto ("3 nuovi messaggi"), che sparisce appena apri la
 *   chat; nessuna notifica se la chat è già aperta. Il contenuto si mostra SOLO se l'utente lo
 *   sceglie nelle Impostazioni ([showPreview], spento di default), e mai per i messaggi a tempo,
 *   "una volta" o da accettare. A telefono bloccato decide Android ("contenuti sensibili"):
 *   altrimenti si vede la versione pubblica, sempre minima.
 */
class Notifier(private val context: Context) {

    /** Mostrare il testo dei messaggi nelle notifiche (impostazione dell'utente). */
    @Volatile var showPreview: () -> Boolean = { false }

    /** Chat attualmente visibile sullo schermo (null = nessuna). */
    @Volatile var activeChatId: Long? = null

    private val nm = context.getSystemService(NotificationManager::class.java)

    /** Testi nella lingua scelta nell'app (anche se diversa da quella del telefono). */
    private val res get() = AppLanguage.localized(context)

    init {
        // L'importanza di un canale esistente non si può cambiare via codice: i vecchi canali
        // vengono rimossi e sostituiti (servizio silenzioso, messaggi con suono e banner).
        OLD_CHANNELS.forEach(nm::deleteNotificationChannel)
        nm.createNotificationChannel(
            NotificationChannel(CH_SERVICE, res.getString(R.string.notif_channel_service), NotificationManager.IMPORTANCE_MIN).apply {
                description = res.getString(R.string.notif_channel_service_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_MESSAGES, res.getString(R.string.notif_channel_messages), NotificationManager.IMPORTANCE_HIGH).apply {
                description = res.getString(R.string.notif_channel_messages_desc)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 250, 150, 250)
                enableLights(true)
                lightColor = 0xFF00A884.toInt()
                setShowBadge(true) // pallino/numero sull'icona dell'app
            }
        )
        // Chiamate: banner in primo piano, senza suono (la suoneria la fa Kumo, finché squilla).
        nm.createNotificationChannel(
            NotificationChannel(CH_CALLS, res.getString(R.string.notif_channel_calls), NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setSound(null, null)
                enableVibration(false)
            }
        )
        // Chiamata in corso: notifica fissa in cima, senza suono (nessun banner: IMPORTANCE_DEFAULT).
        nm.createNotificationChannel(
            NotificationChannel(CH_CALL_ONGOING, res.getString(R.string.notif_channel_call_ongoing), NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
    }

    /**
     * Chiamata in arrivo, finché squilla: pulsanti Rispondi / Rifiuta; a telefono bloccato o con lo
     * schermo spento si apre a tutto schermo (se Android lo permette, vedi [canUseFullScreenCalls]).
     */
    fun incomingCall(contact: Contact) {
        // Kumo già aperto: la schermata di chiamata è davanti, il banner la coprirebbe soltanto.
        if (AppVisibility.foreground) return
        val r = res
        val public = NotificationCompat.Builder(context, CH_CALLS)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.app_name))
            .setContentText(r.getString(R.string.notif_call_incoming))
            .build()
        val person = androidx.core.app.Person.Builder().setName(contact.name).setImportant(true).build()
        val show = callIntent(answer = false)
        val n = NotificationCompat.Builder(context, CH_CALLS)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(contact.name)
            .setContentText(r.getString(R.string.notif_call_incoming))
            .setStyle(
                NotificationCompat.CallStyle.forIncomingCall(
                    person, actionIntent(CallActionReceiver.ACTION_DECLINE), callIntent(answer = true),
                )
            )
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setOngoing(true)
            .setFullScreenIntent(show, true)
            .setContentIntent(show)
            .build()
        runCatching { notify(CALL_ID, n) }
    }

    fun cancelCall() {
        NotificationManagerCompat.from(context).cancel(CALL_ID)
    }

    /** Notifica fissa della chiamata in uscita / in corso (quella del servizio [CallService]). */
    fun ongoingCall(state: CallState, contact: Contact?): Notification {
        val r = res
        val text = when (state) {
            is CallState.Outgoing -> r.getString(if (state.ringing) R.string.call_ringing else R.string.call_connecting)
            is CallState.Active -> r.getString(if (state.reconnecting) R.string.call_reconnecting else R.string.notif_call_ongoing)
            else -> r.getString(R.string.notif_call_ongoing)
        }
        val public = NotificationCompat.Builder(context, CH_CALL_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.app_name))
            .setContentText(r.getString(R.string.notif_call_ongoing))
            .build()
        val person = androidx.core.app.Person.Builder()
            .setName(contact?.name ?: r.getString(R.string.app_name)).setImportant(true).build()
        return NotificationCompat.Builder(context, CH_CALL_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(contact?.name ?: r.getString(R.string.app_name))
            .setContentText(text)
            // Stile "chiamata": in cima alle notifiche, con il pulsante rosso Riaggancia sempre visibile.
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(person, actionIntent(CallActionReceiver.ACTION_HANG_UP)))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (state is CallState.Active) setWhen(state.since).setUsesChronometer(true).setShowWhen(true)
                else setShowWhen(false)
            }
            .setContentIntent(callIntent(answer = false))
            .build()
    }

    fun updateOngoingCall(state: CallState, contact: Contact?) {
        runCatching { notify(CALL_ONGOING_ID, ongoingCall(state, contact)) }
    }

    /**
     * Android 14+: le chiamate a tutto schermo (anche a telefono bloccato) richiedono un permesso
     * che l'utente può togliere. false = la chiamata arriva solo come notifica.
     */
    fun canUseFullScreenCalls(): Boolean = Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()

    /** Impostazione di sistema per permettere le chiamate a tutto schermo (Android 14+). */
    fun fullScreenCallsSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, android.net.Uri.parse("package:" + context.packageName))

    /** Apre Kumo sulla schermata di chiamata ([answer] = e risponde subito). */
    private fun callIntent(answer: Boolean): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_LAUNCH_TOKEN, LAUNCH_TOKEN)
            .putExtra(MainActivity.EXTRA_CALL_ANSWER, answer)
        return PendingIntent.getActivity(
            context, if (answer) REQ_CALL_ANSWER else REQ_CALL_SHOW, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun actionIntent(action: String): PendingIntent =
        PendingIntent.getBroadcast(
            context, action.hashCode(),
            Intent(context, CallActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Chiamata persa (nessuno ha risposto, o era già finita prima che rispondessi). */
    fun missedCall(contact: Contact) {
        val r = res
        val public = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.app_name))
            .setContentText(r.getString(R.string.notif_call_missed))
            .build()
        val n = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(contact.name)
            .setContentText(r.getString(R.string.notif_call_missed))
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setAutoCancel(true)
            .setContentIntent(openIntent(contact.id))
            .build()
        notify(MESSAGE_BASE_ID + contact.id.toInt(), n)
    }

    /**
     * true se l'utente vedrà e sentirà le notifiche dei messaggi: permesso concesso, notifiche
     * dell'app attive e canale "Messaggi" non silenziato.
     */
    fun messageAlertsEnabled(): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val importance = nm.getNotificationChannel(CH_MESSAGES)?.importance ?: return false
        return importance >= NotificationManager.IMPORTANCE_HIGH
    }

    /** Impostazioni di sistema delle notifiche di TuIo (canale Messaggi se le notifiche sono attive). */
    fun messageSettingsIntent(): Intent =
        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, CH_MESSAGES)
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }

    /**
     * Notifica di servizio: statica e minimale. Spiega che si può togliere: da Android 14 basta
     * scorrerla via (il servizio resta attivo); prima si spegne dalle impostazioni notifiche.
     */
    fun serviceNotification(): Notification {
        val r = res
        val hint = r.getString(if (Build.VERSION.SDK_INT >= 34) R.string.notif_service_hint_swipe else R.string.notif_service_hint_settings)
        return NotificationCompat.Builder(context, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.notif_service_title))
            .setContentText(hint)
            .setStyle(NotificationCompat.BigTextStyle().bigText(hint))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setShowWhen(false)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent(null))
            .build()
    }

    /**
     * Nuovo messaggio: suono + banner con il nome del contatto (mai il contenuto).
     * [unreadCount] = messaggi non letti di quel contatto, letti dal database (sopravvive al
     * riavvio dell'app); il launcher lo usa per il numerino sull'icona.
     */
    fun incomingMessage(
        contact: Contact, message: Message, unreadCount: Int, mentionedBy: String? = null, readableText: String? = null,
    ) {
        // Chat già aperta: il messaggio si vede subito, nessuna notifica.
        if (activeChatId == contact.id) return
        // Chat silenziata: nessuna notifica, tranne quando mi menzionano in un gruppo.
        if (contact.isMuted() && mentionedBy == null) return
        val count = unreadCount.coerceAtLeast(1)
        val r = res
        val countText = r.resources.getQuantityString(R.plurals.notif_new_messages, count, count)
        val preview = if (showPreview()) previewLine(message, readableText) else null
        val text = when {
            message.state == MessageState.PENDING_APPROVAL -> r.getString(R.string.notif_message_pending)
            preview != null -> preview
            // Gruppi: chi mi ha menzionato ("@io"), senza il testo del messaggio.
            mentionedBy != null -> r.getString(R.string.notif_mentioned, mentionedBy)
            else -> countText
        }
        val public = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.app_name))
            .setContentText(r.resources.getQuantityString(R.plurals.notif_new_messages, 1, 1))
            .build()
        val n = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(contact.name)
            .setContentText(text)
            .apply {
                if (preview != null) {
                    setStyle(NotificationCompat.BigTextStyle().bigText(preview))
                    if (count > 1) setSubText(countText)
                }
            }
            .setNumber(count)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL) // Android < 8 (dalla 8 decide il canale)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setOnlyAlertOnce(false) // suona a ogni nuovo messaggio, non solo al primo
            .setAutoCancel(true)
            .setContentIntent(openIntent(contact.id))
            .build()
        notify(MESSAGE_BASE_ID + contact.id.toInt(), n)
    }

    /**
     * Anteprima del messaggio per la notifica (solo se l'utente l'ha scelta). null = niente
     * contenuto: messaggi a tempo e "una volta" (resterebbero nelle notifiche dopo essere spariti),
     * da accettare (nascosti finché non li accetti) e avvisi dei gruppi.
     */
    private fun previewLine(m: Message, readableText: String?): String? {
        if (m.state == MessageState.PENDING_APPROVAL || m.isViewOnce || m.expireMs != null || m.hidden) return null
        val r = res
        fun withCaption(@androidx.annotation.StringRes label: Int) =
            r.getString(label) + (m.caption?.let { ": " + it.replace('\n', ' ') } ?: "")
        val body = when {
            m.kind == MessageKind.TEXT -> (readableText ?: com.example.tuio.data.Polls.plain(m.body)).trim()
            m.isGif -> "GIF"
            m.isImage -> withCaption(R.string.home_preview_photo)
            m.isVideo -> withCaption(R.string.home_preview_video)
            m.isAudio -> r.getString(R.string.home_preview_voice)
            m.kind == MessageKind.FILE -> (m.caption ?: m.body).replace('\n', ' ')
            else -> return null
        }.take(MAX_PREVIEW_CHARS)
        if (body.isEmpty()) return null
        // Gruppi: chi l'ha scritto, come nelle altre app.
        return m.senderName?.let { "$it: $body" } ?: body
    }

    /**
     * Invito a un gruppo: "Ivan ti vuole nel gruppo «Gita»" (frase senza genere). Si accetta o
     * rifiuta dall'elenco delle chat.
     */
    fun groupInvite(fromName: String, groupName: String) {
        val r = res
        val text = r.getString(R.string.notif_group_invited, fromName, groupName)
        val public = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.app_name))
            .setContentText(r.getString(R.string.notif_group_invite_title))
            .build()
        val n = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(text)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setAutoCancel(true)
            .setContentIntent(openIntent(null))
            .build()
        notify(GROUP_INVITE_ID, n)
    }

    /** Un membro di un mio gruppo chiede di aggiungerci ai contatti (si risponde dall'elenco chat). */
    fun peerRequest(name: String, groupName: String?) {
        val r = res
        val text = r.getString(R.string.notif_peer_request, name, groupName.orEmpty())
        val public = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.app_name))
            .setContentText(r.getString(R.string.notif_peer_request_title))
            .build()
        val n = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(r.getString(R.string.notif_peer_request_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setAutoCancel(true)
            .setContentIntent(openIntent(null))
            .build()
        notify(PEER_REQUEST_ID, n)
    }

    /** Messaggi letti: la notifica del contatto sparisce. */
    fun clearForContact(contactId: Long) {
        NotificationManagerCompat.from(context).cancel(MESSAGE_BASE_ID + contactId.toInt())
    }

    private fun notify(id: Int, n: Notification) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED || Build.VERSION.SDK_INT < 33
        ) {
            NotificationManagerCompat.from(context).notify(id, n)
        }
    }

    private fun openIntent(contactId: Long?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .apply {
                contactId?.let {
                    putExtra(MainActivity.EXTRA_CONTACT_ID, it)
                    putExtra(MainActivity.EXTRA_LAUNCH_TOKEN, LAUNCH_TOKEN)
                }
            }
        return PendingIntent.getActivity(
            context, contactId?.toInt() ?: 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        const val SERVICE_ID = 1
        private const val MESSAGE_BASE_ID = 1000
        private const val GROUP_INVITE_ID = 999
        private const val PEER_REQUEST_ID = 998
        private const val CALL_ID = 997
        private const val MAX_PREVIEW_CHARS = 300
        const val CALL_ONGOING_ID = 996
        private const val REQ_CALL_SHOW = 900_001
        private const val REQ_CALL_ANSWER = 900_002
        private const val CH_CALLS = "calls"
        private const val CH_CALL_ONGOING = "call_active"
        private val OLD_CHANNELS = listOf("service", "service_quiet", "service_hidden", "messages", "call_ongoing")
        private const val CH_SERVICE = "service_bg"
        private const val CH_MESSAGES = "messages_alert"

        /**
         * Segreto casuale (solo in memoria) messo nelle notifiche: MainActivity apre una chat solo se
         * l'intent lo contiene. Così un'altra app non può aprire una chat (e farla risultare letta).
         */
        val LAUNCH_TOKEN: String = java.util.UUID.randomUUID().toString()
    }
}
