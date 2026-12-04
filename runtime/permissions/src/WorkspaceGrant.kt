package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.card.CardNames
import com.mindtravel.reduction.runtime.api.io.EntryFile
import com.mindtravel.reduction.runtime.api.io.SavePolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Grants to the application-owned card library, independent of a project directory's write flag. */
data class WorkspaceGrant(
    val personal: Boolean = false,
    val card: Set<String> = emptySet(),
    val cardNames: Set<String>? = null,
    val denyTools: Set<String> = emptySet(),
    val usePersonalCards: Boolean = false
) {
    fun permitsTool(name: String): Boolean = name !in denyTools

    fun permits(effect: String, name: String): Boolean =
        permitsTool("card") && effect in card && (cardNames == null || name in cardNames)

    /** The same effective card scope is shown to the Assistant, Orchestrator and Staff. */
    fun cardPermissions(): JSONObject = JSONObject()
        .put("card", JSONArray(if (permitsTool("card")) card.sorted() else emptyList<String>()))
        .put("cardNames", cardNames?.let { JSONArray(it.sorted()) } ?: JSONObject.NULL)
        .put("usePersonalCards", usePersonalCards)
        .put("library", if (usePersonalCards) "personal" else "workspace")

    companion object {
        private val effects = setOf("read", "deliver", "export", "edit")
        private val attributes = setOf("profile", "card", "cardNames", "denyTools", "usePersonalCards")

        /** Each workspace row is an independent entry; an invalid row is skipped, not fatal. */
        internal val declaration: EntryFile<WorkspaceGrant> = EntryFile(
            name = "workspaces.json",
            writes = 1,
            reads = 1..1,
            parse = { project, value -> parseRow(project, value as? JSONObject ?: error("不是对象")) },
            render = ::renderRow,
            onUnreadableSave = SavePolicy.Refuse,
            report = { Logs.add(it) }
        )

        fun parse(assignments: JSONObject): Map<String, WorkspaceGrant> = declaration.parseEntries(assignments)

        private fun renderRow(grant: WorkspaceGrant): JSONObject = JSONObject().apply {
            if (grant.personal) put("profile", "personal")
            put("card", JSONArray(grant.card.sorted()))
            grant.cardNames?.let { put("cardNames", JSONArray(it.sorted())) }
            if (grant.denyTools.isNotEmpty()) put("denyTools", JSONArray(grant.denyTools.sorted()))
            if (grant.usePersonalCards) put("usePersonalCards", true)
        }

        private fun parseRow(project: String, row: JSONObject): WorkspaceGrant {
            require(project.isNotBlank()) { "工作区标识为空" }
            require(attributes.containsAll(row.keys().asSequence().toSet())) { "工作区权限字段无效" }
            val personal = row.has("profile")
            if (personal) require(row.getString("profile") == "personal") { "未知工作区配置" }
            fun strings(key: String): Set<String> {
                val array = row.getJSONArray(key)
                val values = (0 until array.length()).map { array.getString(it) }
                require(values.all(String::isNotBlank) && values.distinct().size == values.size) { "重复或空的工作区授权" }
                return values.toSet()
            }
            val card = if (row.has("card")) strings("card") else emptySet()
            require(effects.containsAll(card) && (card.isEmpty() || "read" in card)) { "卡片动作授权无效" }
            // Agent edits automatically deliver a snapshot to the originating conversation.
            require("edit" !in card || "deliver" in card) { "卡片编辑需同时授权读取和交付" }
            val names = if (row.has("cardNames")) strings("cardNames") else null
            require(names == null || names.all { CardNames.cleanName(it) == it }) { "卡片授权需填写规范全名" }
            val denied = if (row.has("denyTools")) strings("denyTools") else emptySet()
            require(denied.none { it == "read" || it == "read_workspace" } && denied.all { it.matches(Regex("[a-z][a-z0-9_]*")) }) { "无法禁用工作区基线或无效工具名" }
            val live = row.opt("usePersonalCards") ?: false
            require(live is Boolean && (!live || personal && card.isNotEmpty())) { "原卡操作需要个人工作区和显式卡库授权" }
            return WorkspaceGrant(personal, card, names, denied, live)
        }
    }
}

/** Reload from the host's config for each decision. A missing or invalid policy falls back to the bundled one. */
internal class WorkspaceGrantSource(private val file: File?, private val bundled: Map<String, WorkspaceGrant>) {
    fun forProject(project: String, default: WorkspaceGrant = WorkspaceGrant()): WorkspaceGrant {
        val assignments = readAssignments()
        return assignments[project] ?: bundled[project] ?: default
    }

    private fun readAssignments(): Map<String, WorkspaceGrant> {
        if (file == null) return bundled
        val document = WorkspaceGrant.declaration.readDocument(file) ?: return bundled
        val assignments = WorkspaceGrant.declaration.parseEntries(document).toMutableMap()
        // A broken personal row must not remove the bundled personal grant.
        if (document.has("personal") && "personal" !in assignments) bundled["personal"]?.let { assignments["personal"] = it }
        return assignments
    }
}
