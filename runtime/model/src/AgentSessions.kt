package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException

/**
 * One coding-assistant session as its program reports it right now: who runs it, where, and how far
 * it is. [title] and [latest] are the program's own short labels, read on demand and never stored.
 */
data class AgentSessionInfo(
    val id: String, val agent: String, val state: String, val folder: String,
    val title: String, val latest: String, val updatedAt: Long,
)

/** One entry of a session's conversation: a message (`role` user/assistant) or a tool step (`state`). */
data class AgentSessionEntry(val kind: String, val role: String, val text: String, val state: String)

/**
 * Every coding-assistant session one program keeps on this computer, whoever started it: Reduction's
 * workers and the person's own. They are only looked at here: a ticket's session is steered through
 * its ticket, and the person's own sessions stay theirs. The program is the only record of them.
 */
interface AgentSessions {
    /** The sessions that can be read; one the program cannot name yet is left out. */
    fun list(signal: CancelSignal): List<AgentSessionInfo>
    fun read(id: String, limit: Int, signal: CancelSignal): List<AgentSessionEntry>
    /** The session a ticket's saved continuation of this program points at; null when it names none. */
    fun sessionOf(continuation: ModelContinuation): String?
}

/**
 * The sessions of every installed program behind one list, for the task panel. An id is
 * `<provider>/<program's id>`, so a read reaches the program that owns the session; nothing here
 * knows any program by name.
 */
class AgentSessionDirectory(private val programs: Map<String, AgentSessions>) {
    fun list(signal: CancelSignal): JSONObject {
        val rows = JSONArray(); val unavailable = JSONArray()
        for ((provider, program) in programs) {
            val sessions = try { program.list(signal) } catch (failure: CancellationException) { throw failure }
                catch (failure: Exception) { unavailable.put(JSONObject().put("program", provider).put("reason", reason(failure))); continue }
            for (session in sessions.sortedByDescending { it.updatedAt }) rows.put(JSONObject()
                .put("id", "$provider/${session.id}").put("agent", session.agent).put("state", session.state)
                .put("folder", session.folder).put("title", session.title.take(PREVIEW)).put("latest", session.latest.take(PREVIEW))
                .put("updatedAt", session.updatedAt))
        }
        return JSONObject().put("sessions", rows).put("unavailable", unavailable)
    }

    fun read(id: String, limit: Int, signal: CancelSignal): JSONObject {
        val cut = id.indexOf('/')
        val program = if (cut > 0) programs[id.substring(0, cut)] else null
        require(program != null && cut < id.length - 1) { "没有这个会话：$id" }
        val entries = program.read(id.substring(cut + 1), limit.coerceIn(1, 100), signal)
        return JSONObject().put("id", id).put("entries", JSONArray(entries.map {
            JSONObject().put("kind", it.kind).apply {
                if (it.kind == "tool") put("name", it.text).put("state", it.state) else put("role", it.role).put("text", it.text)
            }
        }))
    }

    /** The listed id of the session a ticket's continuation points at, or null. */
    fun sessionOf(continuation: ModelContinuation): String? {
        val provider = continuation.binding.provider
        return programs[provider]?.let { program -> runCatching { program.sessionOf(continuation) }.getOrNull() }?.let { "$provider/$it" }
    }

    companion object {
        private const val PREVIEW = 200

        fun of(plugins: List<SubscriptionModelPlugin>): AgentSessionDirectory =
            AgentSessionDirectory(plugins.mapNotNull { plugin -> plugin.sessions?.let { plugin.provider to it } }.toMap())

        fun reason(failure: Throwable): String = failure.message?.takeIf(String::isNotBlank)?.take(200) ?: failure.javaClass.simpleName
    }
}
