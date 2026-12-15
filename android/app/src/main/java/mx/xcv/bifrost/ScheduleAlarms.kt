package mx.xcv.bifrost

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Exact alarms for layer 6 schedules.
 *
 * Due schedules used to be found only by the watchdog's
 * 15-second tick, which the system may defer for long stretches
 * while the phone sleeps: a schedule set for 09:00 fired whenever
 * the tick next ran. The earliest pending schedule now also arms
 * an AlarmManager alarm that wakes the device at its minute; the
 * tick stays as a backstop. When the exact-alarm permission is
 * not granted (Android 12 and later gate it), arming falls back
 * to an inexact allow-while-idle alarm, and the Permissions
 * section offers the grant in place.
 */
object ScheduleAlarms {

    const val ACTION_DUE = "mx.xcv.bifrost.SCHEDULE_DUE"

    private const val REQUEST_CODE = 0x5CED

    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = context.getSystemService(AlarmManager::class.java)
        return am?.canScheduleExactAlarms() ?: false
    }

    /** Arm an alarm for the earliest pending schedule, or clear it. */
    fun armNext(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(app)
        val next = Automation.nextScheduleAt(app)
        if (next == null) {
            am.cancel(pi)
            return
        }
        try {
            if (canScheduleExact(app)) {
                am.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, next, pi
                )
            } else {
                am.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, next, pi
                )
            }
        } catch (e: Exception) {
            // Permission revoked between check and call, or any
            // other platform refusal: try the inexact form, and
            // the watchdog tick remains as the last backstop.
            try {
                am.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, next, pi
                )
            } catch (e2: Exception) {
                // Tick backstop only.
            }
        }
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, ScheduleAlarmReceiver::class.java)
            .setAction(ACTION_DUE)
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }
}

/** Fires the due schedules, then arms the next one. */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ScheduleAlarms.ACTION_DUE) return
        val app = context.applicationContext
        Automation.fireDue(app)
        ScheduleAlarms.armNext(app)
    }
}
