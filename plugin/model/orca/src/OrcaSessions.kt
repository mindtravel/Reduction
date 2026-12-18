package com.mindtravel.reduction.plugin.model.orca

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.model.AgentSessionAction
import com.mindtravel.reduction.runtime.model.AgentSessionEntry
import com.mindtravel.reduction.runtime.model.AgentSessionInfo
import com.mindtravel.reduction.runtime.model.AgentSessions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Every agent Orca lists on this computer: the chats Reduction launched for tickets, and the chats and
 * terminal agents the person opened in Orca. Orca is their only record; each call asks it again.
 *
 * A chat can be read, messaged, steered to stop and handed off. A terminal agent can be read and
 * handed off once it has reported to Orca (Orca refuses messages to terminals); before that it has
 * no session id and is only listed.
 */
internal class OrcaSessions(private val cli: () -> OrcaCli) : AgentSessions {
    override fun list(signal: CancelSignal): List<AgentSessionInfo> = agents(cli(), signal).map { row ->
        val id = text(row, "orcaSessionId")
        val chat = text(row, "kind") == "chat"
        AgentSessionInfo(
            id = id.ifBlank { UNREPORTED + text(row, "paneKey") }, agent = text(row, "agent"), state = text(row, "state"),
            folder = text(row, "worktreeId").substringAfter("::", ""), title = text(row, "title"),
            latest = text(row, "lastAssistantMessage"), updatedAt = row.optLong("updatedAt"),
            actions = when {
                id.isBlank() -> emptySet()
                chat -> AgentSessionAction.entries.toSet()
                else -> setOf(AgentSessionAction.READ, AgentSessionAction.HAND_OFF)
            })
    }

    @Volatile private var installed: Pair<Long, List<String>>? = null

    /** The assistants Orca can launch here; asked once a minute, as the panel lists sessions every few seconds. */
    override fun agents(signal: CancelSignal): List<String> {
        installed?.takeIf { System.nanoTime() - it.first < 60_000_000_000L }?.let { return it.second }
        val list = cli().call(listOf("agent", "installed"), signal = signal).optJSONArray("agents") ?: JSONArray()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it)?.let { agent -> text(agent, "id") }?.takeIf { it.matches(OrcaPlugin.AGENT) } }
            .also { installed = System.nanoTime() to it }
    }

    override fun read(id: String, limit: Int, signal: CancelSignal): List<AgentSessionEntry> {
        val read = cli().call(listOf("agent", "read", handle(id), "--limit", limit.toString()), signal = signal)
        return entries(read).map {
            if (text(it, "kind") == "tool") AgentSessionEntry("tool", "", text(it, "name"), text(it, "state"))
            else AgentSessionEntry("message", text(it, "role"), text(it, "text"), "")
        }
    }

    override fun send(id: String, text: String, signal: CancelSignal) = chat(id, text, null, signal, now = false)

    /** Orca has no command that ends a chat's turn; the running turn is steered to end at once. */
    override fun stop(id: String, signal: CancelSignal) = chat(id, STOP, null, signal, now = true)

    override fun handOff(id: String, agent: String, signal: CancelSignal): String {
        val choice = requireNotNull(OrcaChoice.parse(agent)) { "Orca 助手名称无效：$agent" }
        val orca = cli()
        val source = agents(orca, signal).firstOrNull { text(it, "orcaSessionId") == id }
            ?: throw IllegalArgumentException("Orca 里没有这个会话")
        val worktree = text(source, "worktreeId").ifBlank { throw OrcaError("no_workspace", "这个会话没有所在的工作区，无法交接") }
        val messages = read(id, 100, signal).filter { it.kind == "message" && it.text.isNotBlank() }
            .map { ChatMessage(if (it.role == "assistant") Role.ASSISTANT else Role.USER, it.text) }
        val prompt = (HANDED.format(text(source, "agent").ifBlank { "another assistant" }) + OrcaSession.handover(messages)).take(OrcaSession.PROMPT_CHARS)
        val folder = File(worktree.substringAfter("::")).takeIf { it.isDirectory }
        val result = orca.call(listOf("agent", "launch", "--agent", choice.agent, "--surface", "chat", "--worktree", "id:$worktree") +
            (choice.model?.let { listOf("--model", it) } ?: emptyList()) + listOf("--prompt", prompt), folder, signal)
        return result.optJSONObject("outcome")?.let { text(it, "sessionId") }?.ifBlank { null }
            ?: throw OrcaError("no_session", "Orca 没有以对话方式启动接手的助手")
    }

    override fun sessionOf(continuation: ModelContinuation): String? =
        continuation.payload.takeIf { continuation.binding.provider == OrcaPlugin.PROVIDER && it.matches(SESSION) }

    private fun chat(id: String, text: String, directory: File?, signal: CancelSignal, now: Boolean) =
        send(cli(), handle(id), text, directory, signal, now)

    companion object {
        /** Listed agents that have not reported to Orca have no session id; they are named by their pane and only listed. */
        private const val UNREPORTED = "pane:"
        private val SESSION = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        private const val STOP = "The person asked you to stop. End this turn now and make no further changes."
        private const val HANDED = "This work was handed to you from a %s session in the same workspace. "

        private fun handle(id: String): String {
            require(id.matches(SESSION)) { "这个会话还没有向 Orca 报到，只能在 Orca 里查看" }
            return "orca_session_id:$id"
        }

        /** Orca prints JSON null for a missing value; org.json would read it as the text "null". */
        fun text(value: JSONObject, key: String): String = if (value.isNull(key)) "" else value.optString(key)

        fun agents(orca: OrcaCli, signal: CancelSignal): List<JSONObject> {
            val list = orca.call(listOf("agent", "list"), signal = signal).optJSONArray("agents") ?: JSONArray()
            return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
        }

        fun entries(read: JSONObject): List<JSONObject> =
            read.optJSONArray("entries")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()

        /** One message to a chat. A lost reply is replayed with its request id, which never sends twice. */
        fun send(orca: OrcaCli, handle: String, text: String, directory: File?, signal: CancelSignal?, now: Boolean) {
            val command = listOf("agent", "send", "--id", handle, "--text", text.take(OrcaSession.PROMPT_CHARS)) +
                if (now) listOf("--now") else emptyList()
            try {
                orca.call(command, directory, signal)
            } catch (unknown: OrcaError) {
                val request = unknown.data.optString("requestId")
                if (!unknown.unknown || request.isBlank()) throw unknown
                orca.call(command + listOf("--retry-request", request), directory, signal)
            }
        }
    }
}
