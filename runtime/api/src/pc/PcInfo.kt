package com.mindtravel.reduction.runtime.api.pc

import org.json.JSONArray
import org.json.JSONObject

/** A successful read-only probe of the paired personal library. */
data class RelayCheck(val checkedAt: Long = System.currentTimeMillis()) {
    fun toJson() = JSONObject().put("checkedAt", checkedAt)
}

data class PcInfo(
    val hostname: String = "",
    val os: String = "",
    val user: String = "",
    val ips: List<String> = emptyList(),
    val time: String = "",
    val hostKey: String = "",
    val relay: RelayCheck? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("hostname", hostname)
        put("os", os)
        put("user", user)
        put("ips", JSONArray(ips))
        put("time", time)
        put("hostKey", hostKey)
        relay?.let { put("relay",it.toJson()) }
    }
}
