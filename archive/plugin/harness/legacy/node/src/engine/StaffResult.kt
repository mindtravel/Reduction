package com.mindtravel.reduction.plugin.harness.legacy.node.engine

import org.json.JSONArray
import org.json.JSONObject

data class StaffResult(val text: String, val stopReason: String = "returned", val blocker: String = "",
    val fulfilled: JSONArray = JSONArray(), val missing: JSONArray = JSONArray(), val pageRequest: JSONObject? = null) {
    fun json() = JSONObject().put("text",text).put("stopReason",stopReason).put("blocker",blocker)
        .put("fulfilled",fulfilled).put("missing",missing)
}
