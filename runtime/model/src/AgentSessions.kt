package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException

/** What the person, or the main session, may do to one session. Its program says it per session. */
enum class AgentSessionAction(val wire: String) { READ("read"), SEND("send"), STOP("stop"), HAND_OFF("hand_off") }

/**
 * One coding-assistant session as its program reports it right now: who runs it, where, and how far
 * it is. [title] and [latest] are the program's own short labels, read on demand and never stored.
 */
data class AgentSessionInfo(
    val id: String, val agent: String, val state: String, val folder: String,
    val title: String, val latest: String, val updatedAt: Long, val actions: Set<AgentSessionAction>,
)

/** One entry of a session's conversation: a message (`role` user/assistant) or a tool step (`state`). */
data class AgentSessionEntry(val kind: String, val role: String, val text: String, val state: String)

/**
 * Every coding-assistant session one program keeps on this computer, whoever started it: Reduction's
 * workers and the person's own. The program is the only record of them; Reduction keeps no copy and
 * a ticket only remembers which session it uses (through its model continuation).
 */
interface AgentSessions {
    fun list(signal: CancelSignal): List<AgentSessionInfo>
    /** The assistants a session of this program can be handed to. */
    fun agents(signal: CancelSignal): List<String>
    fun read(id: String, limit: Int, signal: CancelSignal): List<AgentSessionEntry>
    fun send(id: String, text: String, signal: CancelSignal)
    fun stop(id: String, signal: CancelSignal)
    /** Starts [agent] in the session's folder with the session's recent work; returns the new session's id. */
    fun handOff(id: String, agent: String, signal: CancelSignal): String
    /** The session a ticket's saved continuation of this program points at; null when it names none. */
    fun sessionOf(continuation: ModelContinuation): String?
}

/**
 * The sessions of every installed program behind one list and one set of operations, for the task
 * panel and the main session alike. An id is `<provider>/<program's id>`, so an operation reaches the
 * program that owns the session; nothing here knows any program by name.
 */
class AgentSessionDirectory(private val programs: Map<String, AgentSessions>) {
    val isEmpty get() = programs.isEmpty()

    fun list(signal: CancelSignal): JSONObject {
        val rows = JSONArray(); val unavailable = JSONArray(); val agents = JSONObject()
        for ((provider, program) in programs) {
            val sessions = try { program.list(signal) } catch (failure: CancellationException) { throw failure }
                catch (failure: Exception) { unavailable.put(JSONObject().put("program", provider).put("reason", reason(failure))); continue }
            agents.put(provider, JSONArray(runCatching { program.agents(signal) }.getOrElse { if (it is CancellationException) throw it; emptyList() }))
            for (session in sessions.sortedByDescending { it.updatedAt }) rows.put(JSONObject()
                .put("id", "$provider/${session.id}").put("agent", session.agent).put("state", session.state)
                .put("folder", session.folder).put("title", session.title.take(PREVIEW)).put("latest", session.latest.take(PREVIEW))
                .put("updatedAt", session.updatedAt).put("actions", JSONArray(session.actions.map { it.wire })))
        }
        return JSONObject().put("sessions", rows).put("unavailable", unavailable).put("agents", agents)
    }

    fun read(id: String, limit: Int, signal: CancelSignal): JSONObject {
        val (program, raw) = route(id)
        val entries = program.read(raw, limit.coerceIn(1, 100), signal)
        return JSONObject().put("id", id).put("entries", JSONArray(entries.map {
            JSONObject().put("kind", it.kind).apply {
                if (it.kind == "tool") put("name", it.text).put("state", it.state) else put("role", it.role).put("text", it.text)
            }
        }))
    }

    fun send(id: String, text: String, signal: CancelSignal) {
        require(text.isNotBlank()) { "要发给会话的话不能为空" }
        route(id).let { (program, raw) -> program.send(raw, text, signal) }
    }

    fun stop(id: String, signal: CancelSignal) = route(id).let { (program, raw) -> program.stop(raw, signal) }

    fun handOff(id: String, agent: String, signal: CancelSignal): String {
        require(agent.isNotBlank()) { "请指定接手的助手" }
        val (program, raw) = route(id)
        return "${id.substringBefore('/')}/" + program.handOff(raw, agent, signal)
    }

    /** The listed id of the session a ticket's continuation points at, or null. */
    fun sessionOf(continuation: ModelContinuation): String? {
        val provider = continuation.binding.provider
        return programs[provider]?.let { program -> runCatching { program.sessionOf(continuation) }.getOrNull() }?.let { "$provider/$it" }
    }

    /** One operation, by name, as the panel and the main session's tool both ask for it. */
    fun perform(arguments: JSONObject, signal: CancelSignal): JSONObject {
        val action = arguments.optString("action")
        fun id() = arguments.optString("id").ifBlank { throw IllegalArgumentException("请指定会话编号") }
        return when (action) {
            "list" -> list(signal)
            AgentSessionAction.READ.wire -> read(id(), arguments.optInt("limit", 20), signal)
            AgentSessionAction.SEND.wire -> { send(id(), arguments.optString("text"), signal); JSONObject().put("sent", true) }
            AgentSessionAction.STOP.wire -> { stop(id(), signal); JSONObject().put("stopping", true) }
            AgentSessionAction.HAND_OFF.wire -> JSONObject().put("session", handOff(id(), arguments.optString("agent"), signal))
            else -> throw IllegalArgumentException("action 只能是 list、read、send、stop 或 hand_off")
        }
    }

    private fun route(id: String): Pair<AgentSessions, String> {
        val cut = id.indexOf('/')
        val program = if (cut > 0) programs[id.substring(0, cut)] else null
        require(program != null && cut < id.length - 1) { "没有这个会话：$id" }
        return program to id.substring(cut + 1)
    }

    companion object {
        private const val PREVIEW = 200

        fun of(plugins: List<SubscriptionModelPlugin>): AgentSessionDirectory =
            AgentSessionDirectory(plugins.mapNotNull { plugin -> plugin.sessions?.let { plugin.provider to it } }.toMap())

        fun reason(failure: Throwable): String = failure.message?.takeIf(String::isNotBlank)?.take(200) ?: failure.javaClass.simpleName

        /** The main session's one tool over [perform]. */
        val TOOL = ToolSpec("agent_sessions",
            "本机所有编程助手会话，包括用户自己开的。list 列出；read 看最近内容；send 发一句话；stop 让它停下；hand_off 交给另一个助手接着做。",
            listOf(
                ToolParam("action", "要做的事", choices = listOf("list") + AgentSessionAction.entries.map { it.wire }),
                ToolParam("id", "会话编号，list 给出的 id；list 时不填", required = false),
                ToolParam("text", "send 时要发的话", required = false),
                ToolParam("agent", "hand_off 时接手的助手，从 list 给出的 agents 里选", required = false),
                ToolParam("limit", "read 时读最近几条，默认 20", required = false, jsonType = JsonType.Integer),
            ))
    }
}
