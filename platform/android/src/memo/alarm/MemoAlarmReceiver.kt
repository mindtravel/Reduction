package com.mindtravel.reduction.feature.memo.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mindtravel.reduction.feature.memo.deliverMorningReminder
import com.mindtravel.reduction.feature.memo.data.MemoStoreProvider

/**
 * The morning alarm has come due. What the reminder says is worked out afresh from the
 * to-dos: what is due today, what is overdue, and what has an empty date. Each is brought
 * up once a day, so an alarm that fires twice says nothing the second time.
 */
class MemoAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_REMIND) return
        val app = context.applicationContext
        val core = com.mindtravel.reduction.app.AppCore.get(app)
        val store = MemoStoreProvider.get(app) ?: core.memoStore
        if (core.devices.acceptsSystemAlarm(intent.getStringExtra("providerEpoch"))) deliverMorningReminder(store,core.alarms)
        else core.alarms.reschedule(store)
    }

    companion object {
        const val ACTION_REMIND = "com.mindtravel.reduction.MEMO_REMIND"
    }
}
