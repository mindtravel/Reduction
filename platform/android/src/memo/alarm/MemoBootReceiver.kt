package com.mindtravel.reduction.platform.android.memo.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mindtravel.reduction.platform.android.memo.data.MemoStoreProvider

/**
 * After a restart the system's alarms are gone; the to-dos are not, so the alarms are set
 * again from them.
 */
class MemoBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val core = com.mindtravel.reduction.platform.android.app.AppCore.get(context.applicationContext)
        core.alarms.reschedule(MemoStoreProvider.get(context.applicationContext) ?: core.memoStore)
    }
}
