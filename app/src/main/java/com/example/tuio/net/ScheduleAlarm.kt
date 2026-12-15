package com.example.tuio.net

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.tuio.TuIoApp
import kotlinx.coroutines.launch

/**
 * Wakes Kumo for the next scheduled message, even in Doze. Inexact "allow while idle" alarm: no
 * exact-alarm permission needed; Android may deliver it a few minutes late when the phone sleeps.
 * The connection manager's loop does the real work, this only makes sure it gets to run.
 */
object ScheduleAlarm {
    private const val TAG = "ScheduleAlarm"

    /** Arms the alarm at [at], or cancels it (null = no scheduled messages). */
    fun arm(context: Context, at: Long?) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            context, 0, Intent(context, ScheduleAlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            if (at == null) am.cancel(pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }.onFailure { Log.w(TAG, "arm: ${it.message}") }
    }
}

/** The alarm fired: release the due messages and make sure the service is running to send them. */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = (context.applicationContext as TuIoApp).container
        if (!runCatching { container.identity.hasIdentity }.getOrDefault(false)) return
        val pending = goAsync()
        container.appScope.launch {
            try {
                runCatching { container.repository.releaseDueScheduled() }
                TuIoService.start(context)
                ScheduleAlarm.arm(context, runCatching { container.repository.nextScheduledAt() }.getOrNull())
            } finally {
                pending.finish()
            }
        }
    }
}
