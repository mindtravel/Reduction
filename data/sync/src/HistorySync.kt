package com.mindtravel.reduction.core.sync

import org.json.JSONObject

/** What another device needs of this one's conversation, and what it gives back. */
interface HistorySync {
    fun export(): JSONObject
    fun merge(remote: JSONObject): Boolean
}
