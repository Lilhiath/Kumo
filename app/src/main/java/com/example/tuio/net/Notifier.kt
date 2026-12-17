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
 * Notifications, designed to disturb as little as possible:
 * - Service: Android requires a notification for the service that keeps Kumo always reachable and
 *   does NOT let apps hide it (a channel created already off is turned back on by the system).
 *   Only the user can: the channel has minimum importance and the app guides the user to turn it
 *   off once (see [serviceNotificationVisible]); after that the service runs without a notification.
 * - Messages: a single notification per contact ("3 new messages"), which disappears as soon as
 *   you open the chat; no notification if the chat is already open. The content is shown ONLY if
 *   the user chooses so in Settings ([showPreview], off by default), and never for timed, "once"
 *   or to-be-accepted messages. On a locked phone Android decides ("sensitive content"):
 *   otherwise the public version is shown, always minimal.
 */
class Notifier(private val context: Context) {

    /** Show the message text in notifications (user setting). */
    @Volatile var showPreview: () -> Boolean = { false }

    /** Chat currently visible on screen (null = none). */
    @Volatile var activeChatId: Long? = null

    /** true = no notifications at all (the empty Kumo opened with the anti-coercion PIN is on screen). */
    @Volatile var silenced: () -> Boolean = { false }

    /** Linked computers: told about each message notification (chat, title, text), never hidden chats. */
    @Volatile var linked: ((chatId: Long, title: String, text: String) -> Unit)? = null

    /** Name shown in notifications: hidden chats never show theirs (nor which chat it is). */
    private fun shownName(contact: Contact?) =
        contact?.takeUnless { it.hiddenChat }?.name ?: res.getString(R.string.app_name)

    private val nm = context.getSystemService(NotificationManager::class.java)

    /** Texts in the language chosen in the app (even if different from the phone's). */
    private val res get() = AppLanguage.localized(context)

    init {
        // An existing channel's importance cannot be changed from code: old channels are
        // removed and replaced (silent service, messages with sound and banner).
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
                setShowBadge(true) // dot/number on the app icon
            }
        )
        // Calls: heads-up banner, no sound (Kumo plays the ringtone while it rings).
        nm.createNotificationChannel(
            NotificationChannel(CH_CALLS, res.getString(R.string.notif_channel_calls), NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setSound(null, null)
                enableVibration(false)
            }
        )
        // Ongoing call: persistent notification at the top, no sound (no banner: IMPORTANCE_DEFAULT).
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
     * Incoming call, while ringing: Answer / Decline buttons; on a locked phone or with the screen
     * off it opens full screen (if Android allows it, see [canUseFullScreenCalls]).
     */
    fun incomingCall(contact: Contact, video: Boolean = false) {
        // Kumo already open: the call screen is in front, the banner would only cover it.
        if (AppVisibility.foreground || silenced()) return
        val r = res
        val public = NotificationCompat.Builder(context, CH_CALLS)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.app_name))
            .setContentText(r.getString(R.string.notif_call_incoming))
            .build()
        val person = androidx.core.app.Person.Builder().setName(shownName(contact)).setImportant(true).build()
        val show = callIntent(answer = false)
        val n = NotificationCompat.Builder(context, CH_CALLS)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(shownName(contact))
            .setContentText(r.getString(if (video) R.string.call_incoming_video else R.string.notif_call_incoming))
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

    /** Persistent notification of the outgoing / ongoing call (the one of [CallService]). */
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
            .setName(shownName(contact)).setImportant(true).build()
        return NotificationCompat.Builder(context, CH_CALL_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(shownName(contact))
            .setContentText(text)
            // "Call" style: at the top of notifications, with the red Hang up button always visible.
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
     * Android 14+: full-screen calls (also on a locked phone) require a permission the user can
     * revoke. false = the call arrives only as a notification.
     */
    fun canUseFullScreenCalls(): Boolean = Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()

    /** System setting to allow full-screen calls (Android 14+). */
    fun fullScreenCallsSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, android.net.Uri.parse("package:" + context.packageName))

    /** Opens Kumo on the call screen ([answer] = and answers right away). */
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

    /** Missed call (nobody answered, or it had already ended before I answered). */
    fun missedCall(contact: Contact) {
        if (silenced()) return
        val r = res
        val public = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.app_name))
            .setContentText(r.getString(R.string.notif_call_missed))
            .build()
        val n = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(shownName(contact))
            .setContentText(r.getString(R.string.notif_call_missed))
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setAutoCancel(true)
            .setContentIntent(openIntent(contact.id.takeUnless { contact.hiddenChat }))
            .build()
        notify(if (contact.hiddenChat) HIDDEN_ID else MESSAGE_BASE_ID + contact.id.toInt(), n)
    }

    /**
     * true if the user will see and hear message notifications: permission granted, app
     * notifications enabled and the "Messages" channel not silenced.
     */
    fun messageAlertsEnabled(): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val importance = nm.getNotificationChannel(CH_MESSAGES)?.importance ?: return false
        return importance >= NotificationManager.IMPORTANCE_HIGH
    }

    /** System notification settings for the app (Messages channel if notifications are enabled). */
    fun messageSettingsIntent(): Intent =
        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, CH_MESSAGES)
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }

    /**
     * Service notification: static and minimal. It explains it can be removed: since Android 14 just
     * swipe it away (the service stays active); before that, turn it off in notification settings.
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
     * New message: sound + banner with the contact's name (content only if enabled, see [showPreview]).
     * [unreadCount] = unread messages of that contact, read from the database (survives an app
     * restart); the launcher uses it for the number on the icon.
     */
    fun incomingMessage(
        contact: Contact, message: Message, unreadCount: Int, mentionedBy: String? = null, readableText: String? = null,
    ) {
        // Chat already open: the message is visible right away, no notification.
        if (activeChatId == contact.id || silenced()) return
        // Hidden chat: a generic notification, without name, text or a link to the chat.
        val hidden = contact.hiddenChat
        // Muted chat: no notification, except when I am mentioned in a group.
        if (contact.isMuted() && mentionedBy == null) return
        val count = unreadCount.coerceAtLeast(1)
        val r = res
        val countText = r.resources.getQuantityString(R.plurals.notif_new_messages, count, count)
        val preview = if (showPreview() && !hidden) previewLine(message, readableText) else null
        val text = when {
            hidden -> r.resources.getQuantityString(R.plurals.notif_new_messages, 1, 1)
            message.state == MessageState.PENDING_APPROVAL -> r.getString(R.string.notif_message_pending)
            preview != null -> preview
            // Groups: who mentioned me ("@me"), without the message text.
            mentionedBy != null -> r.getString(R.string.notif_mentioned, mentionedBy)
            else -> countText
        }
        if (!hidden) runCatching { linked?.invoke(contact.id, shownName(contact), text) }
        val public = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setContentTitle(r.getString(R.string.app_name))
            .setContentText(r.resources.getQuantityString(R.plurals.notif_new_messages, 1, 1))
            .build()
        val n = NotificationCompat.Builder(context, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_kumo)
            .setColor(0xFF00A884.toInt())
            .setContentTitle(shownName(contact))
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
            .setDefaults(NotificationCompat.DEFAULT_ALL) // Android < 8 (from 8 on the channel decides)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setOnlyAlertOnce(false) // sounds for every new message, not only the first
            .setAutoCancel(true)
            .setContentIntent(openIntent(contact.id.takeUnless { hidden }))
            .build()
        notify(if (hidden) HIDDEN_ID else MESSAGE_BASE_ID + contact.id.toInt(), n)
    }

    /**
     * Message preview for the notification (only if the user chose it). null = no content: timed
     * and "once" messages (they would stay in notifications after disappearing), messages to accept
     * (hidden until accepted) and group notices.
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
        // Groups: who wrote it, as in other apps.
        return m.senderName?.let { "$it: $body" } ?: body
    }

    /**
     * Group invite: "Ivan invites you to the group «Trip»" (gender-neutral sentence). Accepted or
     * declined from the chat list.
     */
    fun groupInvite(fromName: String, groupName: String) {
        if (silenced()) return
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

    /** A member of one of my groups asks to add each other as contacts (answered from the chat list). */
    fun peerRequest(name: String, groupName: String?) {
        if (silenced()) return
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

    /** Messages read: the contact's notification disappears. */
    fun clearForContact(contactId: Long) {
        NotificationManagerCompat.from(context).cancel(MESSAGE_BASE_ID + contactId.toInt())
    }

    /** The generic notification of hidden chats (they were opened with the Kumo PIN). */
    fun clearHidden() {
        NotificationManagerCompat.from(context).cancel(HIDDEN_ID)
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
        private const val HIDDEN_ID = 995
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
         * Random secret (memory only) put in notifications: MainActivity opens a chat only if the
         * intent contains it. So another app cannot open a chat (and make it look read).
         */
        val LAUNCH_TOKEN: String = java.util.UUID.randomUUID().toString()
    }
}
