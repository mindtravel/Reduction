package com.mindtravel.reduction.runtime.permissions

import org.json.JSONArray
import org.json.JSONObject

/** A declared directory grant, independent of role and model settings. */
data class AgentDirectory(
    val path: String,
    val writable: Boolean,
    val hasWriteFlag: Boolean = true,
    val projectId: String = "",
    /** Card folder names this workspace keeps its memory in; zero or more, never a grant. */
    val cardFolders: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().put("path", path).apply {
        if (hasWriteFlag) put("writable", writable)
        if (projectId.isNotEmpty()) put("projectId", projectId)
        if (cardFolders.isNotEmpty()) put("cardFolders", JSONArray(cardFolders))
    }
}
