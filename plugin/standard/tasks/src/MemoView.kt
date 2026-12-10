package com.mindtravel.reduction.plugin.standard.tasks

import com.mindtravel.reduction.plugin.standard.tasks.storage.DueParser
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * The to-dos as the review card draws them: the three blocks, and for each to-do what it
 * says, the day it is due, and how it stands. The page draws this; it holds no to-dos of its
 * own.
 */
object MemoView {

    /** A null capability means the host has no local reminder provider. */
    fun json(store: MemoStore, reminders: MemoReminders.Capabilities?): String {
        val view = store.view()
        val today = store.today()
        fun block(memos: List<MemoStore.Memo>) = JSONArray().apply {
            for (memo in memos) put(JSONObject().apply {
                put("id", memo.id)
                put("text", memo.text)
                put("done", memo.done)
                put("due", memo.due?.let { DueParser.describe(it, memo.part, today) } ?: DueParser.EMPTY)
                put("part", memo.part?.label.orEmpty())
                put("repeat", memo.repeat?.label.orEmpty())
                put("empty", memo.due == null)
                put("overdue", store.isOverdue(memo))
            })
        }
        return JSONObject().apply {
            put("today", block(view.today))
            put("future", block(view.future))
            put("undated", block(view.undated))
            put("reminders", reminders?.let { JSONObject().put("exact", it.exact).put("notify", it.notify) } ?: JSONObject.NULL)
        }.toString()
    }
}
