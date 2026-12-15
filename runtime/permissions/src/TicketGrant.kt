package com.mindtravel.reduction.runtime.permissions

import org.json.JSONArray
import org.json.JSONObject

/**
 * The single authorization a ticket is granted when it is accepted. It is immutable and its JSON
 * form is the only thing persisted, so the same bytes always describe the same permission.
 *
 * [workspace] is the retired per-workspace card grant, kept verbatim so card decisions have one
 * source. [groups] names the tool groups a fresh ticket may use; [capabilities] is the retired
 * tool-name list, still read so an old row keeps exactly its old gate. A name that is not listed
 * is refused; [LEGACY_ALL] is only written when an old ticket is migrated and therefore inherits
 * the old workspace gate unchanged.
 */
data class TicketGrant(
    val workspace: WorkspaceGrant = WorkspaceGrant(),
    val capabilities: Set<String> = emptySet(),
    val groups: Set<String> = emptySet()
) {
    init {
        require(capabilities.none { it.isBlank() }) { "能力名不能为空" }
        require(groups.none { it.isBlank() }) { "工具组名不能为空" }
    }

    fun permitsCapability(name: String): Boolean =
        workspace.permitsTool(name) && (LEGACY_ALL in capabilities || name in capabilities)

    /** A fresh grant names groups; the workspace's deny list still applies per tool. */
    fun permitsGroup(id: String): Boolean = id in groups

    fun permitsCard(effect: String, name: String): Boolean = workspace.permits(effect, name)

    /**
     * The main session's view: its own reads and card reads stay read-only, while MCP tools keep
     * their declared read or write groups because each write still asks the user to confirm.
     */
    fun readOnly(): TicketGrant = copy(
        workspace = workspace.copy(card = workspace.card.intersect(READ_EFFECTS)),
        capabilities = emptySet(),
        groups = READ_ONLY_GROUPS + groups.filter { it == SEARCH_READ || it.startsWith("mcp.") }
    )

    fun toJson(): JSONObject = JSONObject()
        .put("workspace", workspace.toJson())
        .put("capabilities", JSONArray(capabilities.sorted()))
        .apply { if (groups.isNotEmpty()) put("groups", JSONArray(groups.sorted())) }

    companion object {
        /** A stored grant whose capabilities are "all"; only a migrated old ticket gets this. */
        const val LEGACY_ALL = "*"

        private val keys = setOf("workspace", "capabilities", "groups")

        /** Fields an older release persisted on this grant; ignored so an old ticket still opens. */
        private val retiredKeys = setOf("folders", "network", "irreversible")

        private val readEffects = setOf("read")

        val READ_EFFECTS: Set<String> = readEffects

        /** The harness group a main session carries; members are registered by the harness. */
        const val HARNESS_MAIN = "harness.main.read"
        const val SEARCH_READ = "plugin.search.read"

        /** The main session's whole authority: its own reads, card reads and every workspace's reads. */
        val READ_ONLY_GROUPS: Set<String> = linkedSetOf(HARNESS_MAIN, "card.read", "workspace.read")

        /** The groups a fresh ticket's executor carries; members are registered by the providers. */
        val WORKER_GROUPS: Set<String> = linkedSetOf(
            "harness.worker.mutate",
            "workspace.read", "workspace.mutate",
            "card.read", "card.mutate",
            "plugin.read", "plugin.mutate"
        )

        /** Read-only view of a workspace's cards; every write capability is absent. */
        fun readOnly(workspace: WorkspaceGrant = WorkspaceGrant()): TicketGrant =
            TicketGrant(
                workspace = workspace.copy(card = workspace.card.intersect(readEffects)),
                capabilities = emptySet(),
                groups = READ_ONLY_GROUPS
            )

        /**
         * Derive an old ticket's grant once. [LEGACY_ALL] keeps exactly the old workspace/tool gate,
         * so an upgrade neither loses nor adds a permission.
         */
        fun legacy(workspace: WorkspaceGrant): TicketGrant = TicketGrant(
            workspace = workspace,
            capabilities = setOf(LEGACY_ALL)
        )

        /** Strict: an unknown top-level or nested field is refused, never silently dropped. */
        fun fromJson(value: JSONObject): TicketGrant {
            val current = JSONObject(value.toString())
            for (key in retiredKeys) current.remove(key)
            require(keys.containsAll(current.keys().asSequence().toSet())) { "未知的任务授权字段" }
            val workspace = current.optJSONObject("workspace")?.let(WorkspaceGrant::fromJson)
                ?: throw IllegalArgumentException("任务授权缺少工作区字段")
            val capabilities = current.optJSONArray("capabilities")?.let { array ->
                (0 until array.length()).map { array.opt(it) as? String ?: throw IllegalArgumentException("能力名不是字符串") }.toSet()
            } ?: throw IllegalArgumentException("任务授权缺少能力字段")
            val groups = current.optJSONArray("groups")?.let { array ->
                (0 until array.length()).map { array.opt(it) as? String ?: throw IllegalArgumentException("工具组名不是字符串") }.toSet()
            } ?: emptySet()
            return TicketGrant(workspace, capabilities, groups)
        }

        fun parse(text: String): TicketGrant = fromJson(JSONObject(text))
    }
}

/** Where a card action belongs, for callers that only have a [TicketGrant]. */
fun TicketGrant.cardEffects(): Set<String> = workspace.card
