package com.example.tuio.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.tuio.R
import com.example.tuio.data.TuIoRepository
import com.example.tuio.ui.components.KumoIcon
import com.example.tuio.ui.components.KumoIcons
import com.example.tuio.ui.theme.TextSecondary
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale

/** Scheduled time as shown to the user: "15 Dec 2026, 20:00" in the app language. */
@Composable
fun scheduleLabel(at: Long): String = formatSchedule(at, scheduleLocale())

/** App language (chosen in Settings or the phone's), for the scheduled time. */
@Composable
fun scheduleLocale(): Locale =
    androidx.core.os.ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.ROOT

fun formatSchedule(at: Long, locale: Locale): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(at))

/**
 * When to send a scheduled message: a few quick choices (in an hour, this evening, tomorrow
 * morning) or any date and time. [current] = time already chosen (rescheduling), null = new.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleDialog(current: Long?, onPick: (Long) -> Unit, onDismiss: () -> Unit) {
    var custom by rememberSaveable { mutableStateOf(false) }
    // Picked day (UTC midnight, as the date picker returns it) waiting for the time.
    var day by rememberSaveable { mutableStateOf<Long?>(null) }
    val zone = ZoneId.systemDefault()
    val now = LocalDateTime.now(zone)

    if (!custom) {
        val options = buildList<Pair<Int, LocalDateTime>> {
            add(R.string.schedule_in_1h to now.plusHours(1))
            if (now.hour < 19) add(R.string.schedule_tonight to now.toLocalDate().atTime(20, 0))
            add(R.string.schedule_tomorrow_morning to now.toLocalDate().plusDays(1).atTime(9, 0))
        }.map { (label, time) -> label to time.withSecond(0).withNano(0).atZone(zone).toInstant().toEpochMilli() }
        AlertDialog(
            onDismissRequest = onDismiss,
            icon = { KumoIcon(KumoIcons.Scheduled, null, 28.dp) },
            title = { Text(stringResource(if (current == null) R.string.schedule_title else R.string.schedule_change_time)) },
            text = {
                Column {
                    Text(stringResource(R.string.schedule_text), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    if (current != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.schedule_current, scheduleLabel(current)), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                    Spacer(Modifier.height(8.dp))
                    options.forEach { (label, at) ->
                        ScheduleOption(stringResource(label), scheduleLabel(at)) { onPick(at) }
                    }
                    ScheduleOption(stringResource(R.string.schedule_custom), null) { custom = true }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
        )
        return
    }

    val today = LocalDate.now(zone)
    val lastDay = Instant.ofEpochMilli(System.currentTimeMillis() + TuIoRepository.MAX_SCHEDULE_AHEAD_MS).atZone(zone).toLocalDate()
    val pickedDay = day
    if (pickedDay == null) {
        val initial = current?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() } ?: today
        val dateState = rememberDatePickerState(
            initialSelectedDateMillis = initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            yearRange = today.year..lastDay.year,
            selectableDates = remember(today, lastDay) {
                object : SelectableDates {
                    override fun isSelectableDate(utcTimeMillis: Long): Boolean {
                        val d = Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate()
                        return !d.isBefore(today) && !d.isAfter(lastDay)
                    }
                    override fun isSelectableYear(year: Int) = year in today.year..lastDay.year
                }
            },
        )
        DatePickerDialog(
            onDismissRequest = onDismiss,
            confirmButton = {
                TextButton(onClick = { day = dateState.selectedDateMillis }, enabled = dateState.selectedDateMillis != null) {
                    Text(stringResource(R.string.action_next))
                }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
        ) {
            SecureDialogWindow()
            DatePicker(state = dateState)
        }
        return
    }

    val start = current?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalTime() } ?: now.toLocalTime().plusHours(1)
    val is24h = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val timeState = rememberTimePickerState(initialHour = start.hour, initialMinute = start.minute, is24Hour = is24h)
    val date = Instant.ofEpochMilli(pickedDay).atZone(ZoneOffset.UTC).toLocalDate()
    val at = date.atTime(LocalTime.of(timeState.hour, timeState.minute)).atZone(zone).toInstant().toEpochMilli()
    val valid = at > System.currentTimeMillis() + 30_000 && at <= System.currentTimeMillis() + TuIoRepository.MAX_SCHEDULE_AHEAD_MS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(scheduleLabel(at)) },
        text = {
            SecureDialogWindow()
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                TimePicker(state = timeState)
                if (!valid) {
                    Text(stringResource(R.string.schedule_past), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onPick(at) }, enabled = valid) { Text(stringResource(R.string.schedule_confirm)) }
        },
        dismissButton = { TextButton(onClick = { day = null }) { Text(stringResource(R.string.action_back)) } },
    )
}

@Composable
private fun ScheduleOption(label: String, detail: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        if (detail != null) {
            Spacer(Modifier.width(8.dp))
            Text(detail, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        }
    }
}
