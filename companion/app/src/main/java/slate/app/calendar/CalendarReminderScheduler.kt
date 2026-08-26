package slate.app.calendar

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CalendarContract
import android.text.format.DateFormat
import androidx.core.content.ContextCompat
import slate.app.link.LinkLog
import slate.app.link.SharedLink
import slate.app.settings.WatchSettingsStore
import slate.frame.SdpFrame
import slate.notif.SystemNotifCodec
import java.util.Date

/**
 * Schedules the next calendar EVENT_ALERT when Watch settings `calendarPopup`
 * is on. Fires a call-style full-screen overlay on the watch.
 */
object CalendarReminderScheduler {
    private const val PREFS = "slate_cal_reminders"
    private const val KEY_FIRED = "fired_ids"
    private const val KEY_PENDING_LABEL = "pending_label"
    private const val KEY_PENDING_ID = "pending_id"
    private const val LOOKAHEAD_MS = 24L * 60 * 60 * 1000
    private const val REQ = 71

    fun reschedule(context: Context) {
        val app = context.applicationContext
        val store = WatchSettingsStore.get(app)
        if (!store.current().calendarPopup) {
            cancel(app)
            LinkLog.i("calendar reminders: off (watch setting)")
            return
        }
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            cancel(app)
            LinkLog.w("calendar reminders: no READ_CALENDAR")
            return
        }
        val next = findNextFire(app) ?: run {
            cancel(app)
            LinkLog.i("calendar reminders: nothing upcoming")
            return
        }
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(app)
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_PENDING_LABEL, next.label)
            .putString(KEY_PENDING_ID, next.id)
            .apply()
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.fireAtMs, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.fireAtMs, pi)
            }
            LinkLog.i(
                "calendar reminder armed in ${(next.fireAtMs - System.currentTimeMillis()) / 1000}s " +
                    "label=${next.label}",
            )
        } catch (t: Throwable) {
            LinkLog.w("calendar reminder schedule failed: ${t.message}")
        }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pendingIntent(app))
    }

    fun onFired(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val label = prefs.getString(KEY_PENDING_LABEL, null) ?: "Appointment"
        val id = prefs.getString(KEY_PENDING_ID, null)
        if (id != null) {
            val fired = prefs.getStringSet(KEY_FIRED, emptySet())!!.toMutableSet()
            fired.add(id)
            // Cap memory of fired instances.
            if (fired.size > 64) {
                val trim = fired.toList().sorted().drop(fired.size - 48)
                fired.clear()
                fired.addAll(trim)
            }
            prefs.edit().putStringSet(KEY_FIRED, fired).apply()
        }
        if (WatchSettingsStore.get(app).current().calendarPopup) {
            val gatt = SharedLink.gatt(app)
            if (gatt.metrics.value.connected) {
                gatt.sendMessage(SdpFrame.CHAN_SYSTEM, SystemNotifCodec.encodeEventAlert(label))
                LinkLog.i("calendar EVENT_ALERT sent: $label")
            } else {
                LinkLog.w("calendar reminder fired offline — skipped EVENT_ALERT")
            }
        }
        reschedule(app)
    }

    private data class Pending(val id: String, val fireAtMs: Long, val label: String)

    private fun findNextFire(context: Context): Pending? {
        val now = System.currentTimeMillis()
        val end = now + LOOKAHEAD_MS
        val fired = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_FIRED, emptySet()) ?: emptySet()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(now.toString())
            .appendPath(end.toString())
            .build()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.ALL_DAY,
        )
        var best: Pending? = null
        context.contentResolver.query(
            uri,
            projection,
            null,
            null,
            "${CalendarContract.Instances.BEGIN} ASC",
        )?.use { c ->
            val iId = c.getColumnIndex(CalendarContract.Instances.EVENT_ID)
            val iTitle = c.getColumnIndex(CalendarContract.Instances.TITLE)
            val iBegin = c.getColumnIndex(CalendarContract.Instances.BEGIN)
            val iAll = c.getColumnIndex(CalendarContract.Instances.ALL_DAY)
            while (c.moveToNext()) {
                if (iAll >= 0 && c.getInt(iAll) == 1) continue
                val eventId = if (iId >= 0) c.getLong(iId) else continue
                val begin = if (iBegin >= 0) c.getLong(iBegin) else continue
                if (begin <= now) continue
                val instanceKey = "$eventId:$begin"
                if (instanceKey in fired) continue
                val leadMs = reminderLeadMs(context, eventId)
                val fireAt = begin - leadMs
                if (fireAt <= now) {
                    // Already inside the lead window — fire ASAP.
                    val title = (if (iTitle >= 0) c.getString(iTitle) else null)
                        ?.trim().orEmpty().ifEmpty { "Appointment" }
                    val label = formatLabel(context, title, begin)
                    return Pending(instanceKey, now + 1_000L, label)
                }
                if (best == null || fireAt < best!!.fireAtMs) {
                    val title = (if (iTitle >= 0) c.getString(iTitle) else null)
                        ?.trim().orEmpty().ifEmpty { "Appointment" }
                    best = Pending(instanceKey, fireAt, formatLabel(context, title, begin))
                }
            }
        }
        return best
    }

    private fun reminderLeadMs(context: Context, eventId: Long): Long {
        var minMinutes: Int? = null
        context.contentResolver.query(
            CalendarContract.Reminders.CONTENT_URI,
            arrayOf(CalendarContract.Reminders.MINUTES),
            "${CalendarContract.Reminders.EVENT_ID}=?",
            arrayOf(eventId.toString()),
            null,
        )?.use { c ->
            val iMin = c.getColumnIndex(CalendarContract.Reminders.MINUTES)
            while (c.moveToNext()) {
                if (iMin < 0) continue
                val m = c.getInt(iMin)
                if (m < 0) continue
                minMinutes = minOf(minMinutes ?: m, m)
            }
        }
        val minutes = minMinutes ?: 10
        return minutes.coerceIn(0, 24 * 60) * 60_000L
    }

    private fun formatLabel(context: Context, title: String, beginMs: Long): String {
        val time = DateFormat.getTimeFormat(context).format(Date(beginMs))
        val shortTitle = title.take(24)
        val combined = "$time $shortTitle"
        return combined.take(48)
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
