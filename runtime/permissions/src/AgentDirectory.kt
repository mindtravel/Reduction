package com.mindtravel.reduction.runtime.permissions.grants

import org.json.JSONObject

/** A declared directory grant, independent of role and model settings. */
data class AgentDirectory(val path: String, val writable: Boolean, val hasWriteFlag: Boolean = true, val projectId: String = "") {
    fun toJson(): JSONObject = JSONObject().put("path", path).apply {
        if (hasWriteFlag) put("writable", writable)
        if (projectId.isNotEmpty()) put("projectId", projectId)
    }
}
