package com.example.tuio.ui.chat

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.tuio.R
import com.example.tuio.data.GroupEvent
import com.example.tuio.data.Message
import com.example.tuio.ui.theme.Bar
import com.example.tuio.ui.theme.TextSecondary

/** Testo di un avviso del gruppo ("Ivan ha cambiato la foto del gruppo"), nella lingua dell'app. */
fun groupEventText(context: Context, body: String): String {
    val e = GroupEvent.parse(body) ?: return ""
    val who = e.actor
    return when (e.type) {
        GroupEvent.PHOTO -> if (e.byMe) context.getString(R.string.gev_photo_me) else context.getString(R.string.gev_photo, who)
        GroupEvent.PHOTO_REMOVED -> if (e.byMe) context.getString(R.string.gev_photo_removed_me) else context.getString(R.string.gev_photo_removed, who)
        GroupEvent.NAME -> if (e.byMe) context.getString(R.string.gev_name_me, e.extra) else context.getString(R.string.gev_name, who, e.extra)
        GroupEvent.JOINED -> context.getString(R.string.gev_joined, who)
        GroupEvent.LEFT -> if (e.byMe) context.getString(R.string.gev_left_me) else context.getString(R.string.gev_left, who)
        GroupEvent.REMOVED -> when {
            e.byMe -> context.getString(R.string.gev_removed_me, e.extra)
            who == "?" -> context.getString(R.string.gev_removed, e.extra)
            else -> context.getString(R.string.gev_removed_by, who, e.extra)
        }
        GroupEvent.REMOVED_YOU -> if (who == "?" || who.isEmpty()) context.getString(R.string.gev_removed_you)
            else context.getString(R.string.gev_removed_you_by, who)
        GroupEvent.ADMIN -> if (e.byMe) context.getString(R.string.gev_admin_me, e.extra) else context.getString(R.string.gev_admin, e.extra)
        GroupEvent.ADMIN_YOU -> context.getString(R.string.gev_admin_you)
        GroupEvent.INVITED -> context.getString(R.string.gev_invited_me, e.extra)
        GroupEvent.CALL_DONE -> context.getString(R.string.gev_call_done, e.extra)
        GroupEvent.CALL_OUT_NO_ANSWER -> context.getString(R.string.gev_call_no_answer)
        GroupEvent.CALL_MISSED -> context.getString(R.string.gev_call_missed)
        GroupEvent.SECURE_TWIN -> if (e.byMe) context.getString(R.string.gev_secure_twin_me) else context.getString(R.string.gev_secure_twin, who)
        GroupEvent.DELETED -> if (e.byMe) context.getString(R.string.gev_deleted_me) else context.getString(R.string.gev_deleted, who)
        GroupEvent.TIMER_DELETED -> (e.extra.toIntOrNull() ?: 1).coerceAtLeast(1).let { n ->
            context.resources.getQuantityString(R.plurals.gev_timer_deleted, n, n)
        }
        else -> ""
    }
}

/** Avviso del gruppo al centro della chat, senza bolla (non si risponde, non si reagisce). */
@Composable
fun GroupEventRow(m: Message) {
    val context = LocalContext.current
    val text = remember(m.body) { groupEventText(context, m.body) }
    if (text.isEmpty()) return
    Box(Modifier.fillMaxWidth().padding(vertical = 2.dp), contentAlignment = Alignment.Center) {
        Surface(color = Bar.copy(alpha = 0.92f), shape = RoundedCornerShape(8.dp), modifier = Modifier.widthIn(max = 320.dp)) {
            Text(
                text,
                color = TextSecondary,
                style = MaterialTheme.typography.labelMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            )
        }
    }
}
