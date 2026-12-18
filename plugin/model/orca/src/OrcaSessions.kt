package com.mindtravel.reduction.plugin.model.orca

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.model.AgentSessionEntry
import com.mindtravel.reduction.runtime.model.AgentSessionInfo
import com.mindtravel.reduction.runtime.model.AgentSessions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Every agent Orca lists on this computer: the chats Reduction launched for tickets, and the chats and
 * terminal agents the person opened in Orca. Orca is their only record; each call asks it again.
 * They are only looked at. An agent that has not reported to Orca yet has no session id and is left out.
 */
internal class OrcaSessions(private val cli: () -> OrcaCli) : AgentSessions {
    override fun list(signal: CancelSignal): List<AgentSessionInfo> = agents(cli(), signal).mapNotNull { row ->
        val id = text(row, "orcaSessionId").takeIf { it.matches(SESSION) } ?: return@mapNotNull null
        AgentSessionInfo(id = id, agent = text(row, "agent"), state = text(row, "state"),
            folder = text(row, "worktreeId").substringAfter("::", ""), title = text(row, "title"),
            latest = text(row, "lastAssistantMessage"), updatedAt = row.optLong("updatedAt"))
    }

    override fun read(id: String, limit: Int, signal: CancelSignal): List<AgentSessionEntry> {
        require(id.matches(SESSION)) { "没有这个 Orca 会话：$id" }
        val read = cli().call(listOf("agent", "read", "orca_session_id:$id", "--limit", limit.toString()), signal = signal)
        return entries(read).map {
            if (text(it, "kind") == "tool") AgentSessionEntry("tool", "", text(it, "name"), text(it, "state"))
            else AgentSessionEntry("message", text(it, "role"), text(it, "text"), "")
        }
    }

    override fun sessionOf(continuation: ModelContinuation): String? =
        continuation.payload.takeIf { continuation.binding.provider == OrcaPlugin.PROVIDER && it.matches(SESSION) }

    companion object {
        private val SESSION = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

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
