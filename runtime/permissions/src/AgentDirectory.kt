package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import org.json.JSONObject

/** A declared directory grant, independent of role and model settings. */
data class AgentDirectory(
    val path: String,
    val access: WorkspacePermission,
    val protectGit: Boolean = true,
    val projectId: String = "",
    /** The executor this workspace's tickets get when the request names none; empty uses the settings' one. */
    val executor: String = "",
) {
    val writable: Boolean get() = access.writable

    fun toJson(): JSONObject = JSONObject().put("path", path).put("access", access.wire).put("protectGit", protectGit).apply {
        if (projectId.isNotEmpty()) put("projectId", projectId)
        if (executor.isNotEmpty()) put("executor", executor)
    }

    companion object {
        /** One-time rewrite of an old boolean grant row into the three-tier value. */
        fun migrateLegacyRows(container: JSONObject): Boolean {
            val rows = container.optJSONArray("agentDirectories") ?: return false
            var changed = false
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                if (row.has("access")) continue
                val writable = row.opt("writable") as? Boolean ?: false
                row.remove("writable")
                row.put("access", if (writable) WorkspacePermission.WRITE.wire else WorkspacePermission.READ.wire)
                if (!row.has("protectGit")) row.put("protectGit", true)
                changed = true
            }
            return changed
        }
    }
}
