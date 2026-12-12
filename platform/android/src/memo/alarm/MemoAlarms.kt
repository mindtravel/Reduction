package com.mindtravel.reduction.platform.android.memo.alarm

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.mindtravel.reduction.R
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.plugin.standard.tasks.MemoReminders
import com.mindtravel.reduction.plugin.standard.tasks.storage.DueParser
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Reminds the user of the day's to-dos, through one system alarm each morning at
 * [DAILY_HOUR]. The reminder is about that day: what is due today, and what was due
 * earlier and is still open — brought up again every morning until it is finished or
 * given a new day. To-dos whose date is empty count as tomorrow's and come with the
 * question whether to fill it in. Finishing a to-do takes it out; the record stays.
 *
 * The alarm is set again from the to-dos whenever they change, and after a restart.
 * Without the exact-alarm permission it is still set, only not to the minute; without the
 * notification permission nothing can be shown, and the review card says so.
 */
class MemoAlarms(private val context: Context, private val hour: Int = DAILY_HOUR, private val minute: Int = DAILY_MINUTE, private val epoch: String? = null) : MemoReminders {

    private val manager: AlarmManager? get() = context.getSystemService(AlarmManager::class.java)

    override fun capabilities(): MemoReminders.Capabilities? {
        val alarm = manager ?: return null
        val notifications = context.getSystemService(NotificationManager::class.java)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarm.canScheduleExactAlarms()
        val canNotify = notifications?.areNotificationsEnabled() == true &&
            notifications.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        return MemoReminders.Capabilities(exact = canExact, notify = canNotify)
    }

    /**
     * Sets the morning alarm the to-dos call for, replacing what was set before. It is set
     * whenever any to-do is open: one due on a later day needs it on its day.
     */
    override fun reschedule(store: MemoStore) {
        val alarm = manager ?: return
        alarm.cancel(pending())
        val open = store.open().size
        if (open > 0) set(alarm, nextMorning(store.today()), exact = capabilities()?.exact == true)
        Logs.add("Memo alarm: $open open, ${if (open > 0) "set for the next morning" else "none set"}")
    }

    override fun cancel() { manager?.cancel(pending()) }

    private fun nextMorning(today: LocalDate): Long {
        val zone = ZoneId.systemDefault()
        var day = today
        var at = day.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()
        if (at <= System.currentTimeMillis()) {
            day = day.plusDays(1)
            at = day.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()
        }
        return at
    }

    private fun set(alarm: AlarmManager, at: Long, exact: Boolean) {
        runCatching {
            val intent = pending()
            if (exact) {
                try {
                    alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                    return
                } catch (_: SecurityException) {
                    // The exact-alarm permission can change just before scheduling.
                }
            }
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        }.onFailure { Logs.add("Memo alarm not set: ${it.message}") }
    }

    private fun pending(): PendingIntent {
        val intent = Intent(context, MemoAlarmReceiver::class.java).setAction(MemoAlarmReceiver.ACTION_REMIND).putExtra("providerEpoch",epoch)
        return PendingIntent.getBroadcast(
            context, MORNING_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Shows the reminder for [memos] now, one notification for the lot. */
    override fun show(memos: List<MemoStore.Memo>, store: MemoStore): Boolean {
        if (memos.isEmpty() || capabilities()?.notify != true) return false
        val managerNotification = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel = NotificationChannel(CHANNEL_ID, "待办提醒", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "每天早上提醒当天的待办"
            enableVibration(true)
        }
        managerNotification.createNotificationChannel(channel)

        val today = store.today()
        val unfilled = memos.count { it.due == null }
        val title = when {
            unfilled == memos.size -> ASK_TO_FILL
            memos.size == 1 -> "今天的待办"
            unfilled > 0 -> "${memos.size} 件待办，$unfilled 件没有标记时间，你要补齐吗？"
            else -> "今天 ${memos.size} 件待办"
        }
        val text = memos.joinToString("\n") { memo ->
            memo.text + when {
                memo.due == null -> " · 没有标记时间"
                memo.due!! < today -> " · " + DueParser.describe(memo.due!!, today) + " · 已过期"
                else -> memo.part?.let { " · " + it.label }.orEmpty()
            }
        }
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        val open = PendingIntent.getActivity(
            context, 0, launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(memos.first().text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        return runCatching { managerNotification.notify(NOTIFICATION_ID, notification) }
            .onFailure { Logs.add("Memo notification not shown: ${it.message}") }
            .isSuccess
    }

    companion object {
        /** When the day's reminder goes out. */
        const val DAILY_HOUR = 9
        const val DAILY_MINUTE = 0

        /** The request code of the one alarm there is. */
        private const val MORNING_ID = 9

        /** What the reminder says of to-dos whose date is empty. */
        const val ASK_TO_FILL = "这些没有标记时间，你要补齐吗？"

        private const val CHANNEL_ID = "memo_reminder"
        private const val NOTIFICATION_ID = 4201
    }
}
