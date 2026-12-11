package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.runtime.api.capability.CapabilityId
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** One folder a ticket may touch, with the only write flag that ticket sees. */
data class TicketFolderGrant(val path: String, val writable: Boolean) {
    init {
        require(path.isNotBlank()) { "工单文件夹授权为空" }
    }

    fun toJson(): JSONObject = JSONObject().put("path", path).put("writable", writable)

    companion object {
        private val keys = setOf("path", "writable")

        fun fromJson(value: Any?): TicketFolderGrant {
            val row = value as? JSONObject ?: throw IllegalArgumentException("工单文件夹授权不是对象")
            require(keys.containsAll(row.keys().asSequence().toSet())) { "工单文件夹授权字段无效" }
            return TicketFolderGrant(row.getString("path"), row.getBoolean("writable"))
        }
    }
}

/** What happens when a ticket asks for an action that cannot be undone. */
enum class TicketConfirmation(val wire: String) {
    /** Ask before every irreversible action. */
    EACH("each"),

    /** Ask once for the ticket; later irreversible actions reuse that answer. */
    TICKET("ticket"),

    /** Irreversible actions are refused. */
    FORBIDDEN("forbidden");

    companion object {
        fun fromWire(value: String): TicketConfirmation? = entries.singleOrNull { it.wire == value }
    }
}

/**
 * The single authorization a ticket is granted when it is accepted. It is immutable and its JSON
 * form is the only thing persisted, so the same bytes always describe the same permission.
 *
 * [workspace] is the retired per-workspace card grant, kept verbatim so card decisions have one
 * source. [capabilities] names the tools (the Capability names of the tool layer) a ticket may
 * call. A name that is not listed is refused; [LEGACY_ALL] is only written when an old ticket is
 * migrated and therefore inherits the old workspace gate unchanged.
 */
data class TicketGrant(
    val folders: List<TicketFolderGrant> = emptyList(),
    val workspace: WorkspaceGrant = WorkspaceGrant(),
    val capabilities: Set<String> = emptySet(),
    val network: Boolean = false,
    val irreversible: TicketConfirmation = TicketConfirmation.FORBIDDEN
) {
    init {
        val keys = folders.map { folderKey(it.path) }
        require(keys.distinct().size == keys.size) { "重复的工单文件夹授权" }
        require(capabilities.none { it.isBlank() }) { "能力名不能为空" }
    }

    /** Default deny: an unlisted folder is not reachable, even when another folder is writable. */
    fun permitsFolder(path: String, write: Boolean = false): Boolean {
        val candidate = folderKey(path)
        val match = folders.filter { it ->
            val base = folderKey(it.path)
            candidate == base || candidate.startsWith(if (base == "/") "/" else "$base/")
        }.maxByOrNull { folderKey(it.path).length } ?: return false
        return match.writable || !write
    }

    fun permitsCapability(name: String): Boolean =
        workspace.permitsTool(name) && (LEGACY_ALL in capabilities || name in capabilities)

    /** The same allow-list addressed by the tool layer's stable capability wire name. */
    fun permitsCapability(capability: CapabilityId): Boolean = permitsCapability(capability.wire)

    fun permitsCard(effect: String, name: String): Boolean = workspace.permits(effect, name)

    fun permitsNetwork(): Boolean = network

    /** A ticket that only reads: no folder write and no write capability. */
    fun readOnly(): TicketGrant = copy(
        folders = folders.map { it.copy(writable = false) },
        workspace = workspace.copy(card = workspace.card.intersect(READ_EFFECTS)),
        capabilities = MAIN_SESSION_CAPABILITIES,
        network = false,
        irreversible = TicketConfirmation.FORBIDDEN
    )

    fun toJson(): JSONObject = JSONObject()
        .put("folders", JSONArray(folders.map { it.toJson() }))
        .put("workspace", workspace.toJson())
        .put("capabilities", JSONArray(capabilities.sorted()))
        .put("network", network)
        .put("irreversible", irreversible.wire)

    companion object {
        /** A stored grant whose capabilities are "all"; only a migrated old ticket gets this. */
        const val LEGACY_ALL = "*"

        private val keys = setOf("folders", "workspace", "capabilities", "network", "irreversible")
        private val readEffects = setOf("read")

        val READ_EFFECTS: Set<String> = readEffects

        /**
         * The main session's whole authority: read the ticket and the cards, answer, route. It is
         * derived from a grant, not from a separate list of hidden tools.
         */
        val MAIN_SESSION_CAPABILITIES: Set<String> = linkedSetOf(
            "orchestrator_route", "orchestrator_read", "orchestrator_ticket_note",
            "search_cards", "read_card", "submit_reply"
        )

        /** Read-only view of a workspace's cards and folders; every write capability is absent. */
        fun readOnly(
            workspace: WorkspaceGrant = WorkspaceGrant(),
            folders: List<TicketFolderGrant> = emptyList()
        ): TicketGrant =
            TicketGrant(
                folders = folders.map { it.copy(writable = false) },
                workspace = workspace.copy(card = workspace.card.intersect(readEffects)),
                capabilities = MAIN_SESSION_CAPABILITIES,
                network = false,
                irreversible = TicketConfirmation.FORBIDDEN
            )

        /**
         * Derive an old ticket's grant once. [LEGACY_ALL] keeps exactly the old workspace/tool gate,
         * so an upgrade neither loses nor adds a permission. [folders] are the same folders the old
         * workspace row exposed, each with the same write flag.
         */
        fun legacy(
            workspace: WorkspaceGrant,
            folders: List<TicketFolderGrant> = emptyList(),
            network: Boolean = true
        ): TicketGrant = TicketGrant(
            folders = folders,
            workspace = workspace,
            capabilities = setOf(LEGACY_ALL),
            network = network,
            irreversible = TicketConfirmation.FORBIDDEN
        )

        /** The tool names a fresh ticket may call; the live catalog still applies its own gates. */
        fun freshCapabilities(project: String, personal: Boolean): Set<String> =
            linkedSetOf<String>().apply {
                addAll(WORKSPACE_BASELINE)
                addAll(WorkflowRole.WORKER.supported)
                if (personal) addAll(WorkflowRole.PERSONAL.supported)
                // The personal workspace's cards are the shared library; every workspace sees `card`.
                add("card")
                if (personal) add("organize_cards")
            }

        private val WORKSPACE_BASELINE = setOf(
            "read", "shell", "bash", "card", "workspace_summary",
            "subagent", "list_agents", "send_message", "interrupt_agent",
            "job_list", "job_output", "job_kill", "search_cards", "read_card",
            "orchestrator_report", "orchestrator_ack", "orchestrator_trigger_handback",
            "orchestrator_thread_unrelated"
        )

        /** Strict: an unknown top-level or nested field is refused, never silently dropped. */
        fun fromJson(value: JSONObject): TicketGrant {
            require(keys.containsAll(value.keys().asSequence().toSet())) { "未知的工单授权字段" }
            val folders = value.optJSONArray("folders")?.let { array ->
                (0 until array.length()).map { TicketFolderGrant.fromJson(array.opt(it)) }
            } ?: emptyList()
            val workspace = value.optJSONObject("workspace")?.let(WorkspaceGrant::fromJson)
                ?: throw IllegalArgumentException("工单授权缺少工作区字段")
            val capabilities = value.optJSONArray("capabilities")?.let { array ->
                (0 until array.length()).map { array.opt(it) as? String ?: throw IllegalArgumentException("能力名不是字符串") }.toSet()
            } ?: throw IllegalArgumentException("工单授权缺少能力字段")
            val network = value.opt("network") as? Boolean ?: throw IllegalArgumentException("工单授权的网络字段无效")
            val wire = value.opt("irreversible") as? String ?: throw IllegalArgumentException("工单授权的不可撤销策略无效")
            val irreversible = TicketConfirmation.fromWire(wire)
                ?: throw IllegalArgumentException("未知的不可撤销策略")
            return TicketGrant(folders, workspace, capabilities, network, irreversible)
        }

        fun parse(text: String): TicketGrant = fromJson(JSONObject(text))
    }
}

/** Where a card action belongs, for callers that only have a [TicketGrant]. */
fun TicketGrant.cardEffects(): Set<String> = workspace.card

private fun folderKey(raw: String): String {
    val path = raw.replace('\\', '/').trim().trimEnd('/').ifEmpty { "/" }
    val drive = Regex("^/mnt/([a-zA-Z])(/.*)?$").matchEntire(path)
    val local = if (drive == null) path else drive.groupValues[1] + ":" + drive.groupValues[2]
    return if (Regex("^[A-Za-z]:.*").matches(local)) local.lowercase(Locale.ROOT) else local
}
