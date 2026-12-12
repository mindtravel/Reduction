package com.mindtravel.reduction.plugin.standard.tasks

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore

interface MemoReminders {
    data class Capabilities(val exact: Boolean, val notify: Boolean)

    fun cancel() {}
    fun capabilities(): Capabilities?
    fun reschedule(store: MemoStore)
    fun show(memos: List<MemoStore.Memo>, store: MemoStore): Boolean
}

fun deliverMorningReminder(store: MemoStore, reminders: MemoReminders) {
    try {
        val owed = store.morningReminder()
        if (owed.isNotEmpty() && reminders.show(owed, store)) {
            try {
                store.markReminded(owed)
            } catch (error: MemoStore.SaveFailed) {
                Logs.add("Memo: could not save reminder state: ${error.cause?.message}")
            }
            Logs.add("Memo: morning reminder for ${owed.size} (${owed.count { it.due == null }} with an empty date)")
        }
    } finally {
        reminders.reschedule(store)
    }
}
