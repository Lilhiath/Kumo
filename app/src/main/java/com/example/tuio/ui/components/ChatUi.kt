package com.example.tuio.ui.components

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.tuio.data.MessageState
import com.example.tuio.ui.theme.AvatarColors
import com.example.tuio.ui.theme.Tick
import com.example.tuio.ui.theme.TextSecondary
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Avatar rotondo con l'iniziale e un colore stabile derivato dal nome. */
@Composable
fun Avatar(name: String, size: Dp = 48.dp, modifier: Modifier = Modifier) {
    val color = AvatarColors[(name.hashCode() and 0x7FFFFFFF) % AvatarColors.size]
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(color.copy(alpha = 0.25f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.trim().take(1).uppercase().ifEmpty { "?" },
            color = color,
            fontWeight = FontWeight.Bold,
            fontSize = (size.value * 0.42f).sp,
        )
    }
}

/**
 * Spunte di un messaggio in uscita:
 * - 🕓 in coda sul telefono (contatto non raggiungibile)
 * - ✓  inviato / arrivato, ma non ancora letto
 * - ✓✓ letto (blu)
 * Nei gruppi ([group]), come nelle altre app: ✓ arrivato ad alcuni, ✓✓ grigie arrivato a tutti,
 * ✓✓ blu letto da tutti.
 */
@Composable
fun StatusTicks(state: MessageState, group: Boolean = false) {
    val icon = when (state) {
        MessageState.QUEUED -> KumoIcons.TickQueued
        MessageState.DELIVERED -> if (group) KumoIcons.TickDelivered else KumoIcons.TickSent
        MessageState.SENT -> KumoIcons.TickSent
        MessageState.READ -> KumoIcons.TickRead
        else -> return
    }
    KumoIcon(icon, null, 16.dp)
}

/** Lingua attuale dell'app (quella scelta nelle Impostazioni o del telefono), per date e orari. */
@Composable
private fun appLocale(): Locale =
    androidx.core.os.ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.ROOT

/** Orario per la lista chat: "14:32", "Ieri", "lunedì" o la data breve nel formato della lingua. */
@Composable
fun listTime(timestamp: Long): String {
    val locale = appLocale()
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = timestamp }
    return when {
        DateUtils.isToday(timestamp) -> DateFormat.getTimeInstance(DateFormat.SHORT, locale).format(Date(timestamp))
        DateUtils.isToday(timestamp + DateUtils.DAY_IN_MILLIS) -> stringResource(R.string.date_yesterday)
        now.timeInMillis - timestamp < 6 * DateUtils.DAY_IN_MILLIS && now.get(Calendar.YEAR) == then.get(Calendar.YEAR) ->
            SimpleDateFormat("EEEE", locale).format(Date(timestamp))
        else -> DateFormat.getDateInstance(DateFormat.SHORT, locale).format(Date(timestamp))
    }
}

/** Separatore di giorno nella chat: "Oggi", "Ieri" o la data estesa nella lingua dell'app. */
@Composable
fun dayLabel(timestamp: Long): String = when {
    DateUtils.isToday(timestamp) -> stringResource(R.string.date_today)
    DateUtils.isToday(timestamp + DateUtils.DAY_IN_MILLIS) -> stringResource(R.string.date_yesterday)
    else -> DateFormat.getDateInstance(DateFormat.LONG, appLocale()).format(Date(timestamp))
}

fun sameDay(a: Long, b: Long): Boolean {
    val ca = Calendar.getInstance().apply { timeInMillis = a }
    val cb = Calendar.getInstance().apply { timeInMillis = b }
    return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) && ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
}

val OnlineGreen = Color(0xFF25D366)
