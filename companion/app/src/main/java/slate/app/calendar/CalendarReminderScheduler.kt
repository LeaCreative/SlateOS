package slate.app.calendar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.AlarmManager
import android.app.PendingIntent
import slate.app.link.LinkLog

/**
 * Calendar EVENT_ALERT full-screen popups were rolled back. Keep the alarm
 * receiver class so any previously armed PendingIntent does not crash; always
 * cancel and never send EVENT_ALERT.
 */
object CalendarReminderScheduler {
    private const val REQ = 71

    fun reschedule(context: Context) {
        cancel(context.applicationContext)
        LinkLog.i("calendar reminders: disabled (popup rollback)")
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pendingIntent(app))
    }

    fun onFired(context: Context) {
        LinkLog.i("calendar reminder fired — EVENT_ALERT suppressed (popup rollback)")
        cancel(context.applicationContext)
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, CalendarReminderReceiver::class.java).apply {
            action = CalendarReminderReceiver.ACTION
        }
        return PendingIntent.getBroadcast(
            context,
            REQ,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

class CalendarReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION) return
        LinkLog.i("calendar reminder alarm fired")
        CalendarReminderScheduler.onFired(context)
    }

    companion object {
        const val ACTION = "slate.app.action.CALENDAR_REMINDER"
    }
}
