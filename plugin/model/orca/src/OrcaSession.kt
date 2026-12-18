package com.mindtravel.reduction.plugin.model.orca

import com.mindtravel.reduction.plugin.model.support.BoundModelSession
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/**
 * One Orca chat that does a worker's turns in the ticket's own folder. The first turn registers the
 * folder with Orca (once) and launches the assistant on its main workspace; later turns send only the
 * new messages to the same chat. Reduction polls the chat from this thread and returns the assistant's
 * last message as the turn's answer.
 *
 * A chat opened on a ticket that already has replies (another executor worked on it, or an earlier chat
 * ended) hands those replies over in its first turn, so the assistant knows what was done.
 *
 * The chat's Orca session id is the session's continuation: the ticket keeps it, so the task panel
 * can tell which listed session is this ticket's, and a restarted Reduction goes on in the same chat.
 */
internal class OrcaSession(
    private val cli: () -> OrcaCli,
    private val choice: OrcaChoice,
    private val effort: String?,
    private val folder: File,
    private val timing: OrcaTiming,
    /** The models Orca lists for the assistant, to find its default model when only an effort is chosen. */
    private val models: (CancelSignal) -> OrcaModels?,
) : BoundModelSession(ModelBinding(OrcaPlugin.PROVIDER, choice.id ?: choice.agent, "cli")) {
    private val agent get() = choice.agent
    private var sessionId: String? = null
    private var selector: String? = null
    /** Fingerprints of the person-side messages already handed to the chat; replies are ours. */
    private var handed: List<String> = emptyList()
    /** Set when the chat was taken over from a saved continuation: it already has everything up to its last reply. */
    private var resumed = false

    override fun exportContinuation(): ModelContinuation? = state { sessionId?.let { ModelContinuation(binding, it) } }

    override fun importContinuation(value: ModelContinuation) = state<Unit> {
        requireBinding(value)
        sessionId = value.payload.ifBlank { throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "Orca 会话编号为空") }
        resumed = true
    }

    override fun negotiate(input: ModelInput): ModelPlan {
        validate(input)
        if (input.requirement == ToolRequirement.REQUIRED)
            throw ModelFailure(ModelFailureKind.UNSUPPORTED, "经 Orca 的助手不能调用 Reduction 的工具，只能担任执行者")
        if (input.requiredOutput != ModelContent.TEXT) throw ModelFailure(ModelFailureKind.UNSUPPORTED, "经 Orca 的助手只返回文字")
        return ModelPlan(ToolEnforcement.NONE)
    }

    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) = invocation(input) {
        negotiate(input)
        val history = input.messages.filter { it.role != Role.SYSTEM && it.role != Role.ASSISTANT }
        val prints = history.map(::fingerprint)
        val fresh = if (resumed) input.messages.drop(input.messages.indexOfLast { it.role == Role.ASSISTANT } + 1)
            .filter { it.role != Role.SYSTEM } else {
            if (prints.size < handed.size || prints.subList(0, handed.size) != handed)
                throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "Orca 对话的历史已被改写，需要新开对话")
            history.drop(handed.size)
        }
        if (fresh.isEmpty()) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "没有要交给 Orca 助手的新消息")
        // Only a new chat's first turn carries earlier replies; an open chat already has its own.
        val text = if (sessionId == null) handover(input.messages) else render(fresh)
        val signal = input.cancellation
        val orca = cli()
        try {
            val sent = sessionId?.let { id ->
                try { send(orca, id, FOLLOW_UP + text, input) } catch (gone: OrcaError) {
                    // A chat taken over after a restart may have been closed in Orca since: start a new one.
                    if (!resumed || gone.unknown) throw gone
                    sessionId = null; null
                }
            } ?: launch(orca, if (resumed) handover(input.messages) else text, input)
            val answer = await(orca, sent, input)
            handed = prints
            resumed = false
            emit(ChatStreamEvent.Content(answer))
            emit(ChatStreamEvent.Finished("stop"))
            emit(ChatStreamEvent.Done)
        } catch (failure: CancellationException) {
            halt(orca); throw failure
        } catch (failure: ModelFailure) {
            throw failure
        } catch (failure: Exception) {
            if (signal.isCancelled) { halt(orca); throw CancellationException("cancelled") }
            throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "经 Orca 的助手没有完成：" + OrcaPlugin.describe(failure), failure)
        }
    }

    /** The text this turn handed over, as the chat records it, to find the turn among the entries. */
    private class Sent(val text: String)

    private fun launch(orca: OrcaCli, text: String, input: ModelInput): Sent {
        OrcaPlugin.readiness(orca.call(listOf("status"), signal = input.cancellation))?.let { throw OrcaError("not_ready", it) }
        val workspace = workspace(orca, input)
        val prompt = (PREAMBLE + text).take(PROMPT_CHARS)
        val before = sessions(orca, input)
        val command = listOf("agent", "launch", "--agent", agent, "--surface", "chat", "--worktree", workspace) +
            modelArguments(input) + listOf("--prompt", prompt)
        val result = try {
            orca.call(command, folder, input.cancellation)
        } catch (unknown: OrcaError) {
            if (!unknown.unknown) throw unknown
            // The launch may have started anyway: adopt it rather than start a second assistant.
            adopt(orca, before, prompt, input)?.let { started(it, "adopted", input); return Sent(prompt) }
            val operation = unknown.data.optString("operationId").ifBlank { throw unknown }
            input.diagnostic?.event("model.delegate_retry", JSONObject().put("operationId", operation))
            try {
                orca.call(command + listOf("--retry-launch", operation), folder, input.cancellation)
            } catch (again: OrcaError) {
                if (!again.unknown) throw again
                adopt(orca, before, prompt, input)?.let { started(it, "adopted", input); return Sent(prompt) } ?: throw again
            }
        }
        val outcome = result.optJSONObject("outcome") ?: JSONObject()
        val id = outcome.optString("sessionId").ifBlank { throw OrcaError("no_session", "Orca 没有以对话方式启动助手") }
        started(id, "launched", input)
        return Sent(prompt)
    }

    /** Orca takes an effort only with a model, so an effort alone names the assistant's default model. */
    private fun modelArguments(input: ModelInput): List<String> {
        val model = choice.model ?: if (effort == null) return emptyList() else
            models(input.cancellation)?.find(null)?.id ?: throw OrcaError("no_default_model", "Orca 没有给出这个助手的默认模型，无法设置推理档位")
        return listOf("--model", model) + if (effort != null) listOf("--effort", effort) else emptyList()
    }

    private fun started(id: String, how: String, input: ModelInput) {
        sessionId = id
        input.diagnostic?.event("model.delegate_started", JSONObject().put("session", id).put("how", how).put("agent", agent)
            .put("model", choice.model ?: "").put("effort", effort ?: ""))
    }

    /** Registers the ticket's folder with Orca once and names its main workspace; no worktree is created. */
    private fun workspace(orca: OrcaCli, input: ModelInput): String {
        selector?.let { return it }
        val repos = orca.call(listOf("repo", "list"), signal = input.cancellation).optJSONArray("repos") ?: JSONArray()
        var repo = (0 until repos.length()).mapNotNull { repos.optJSONObject(it) }.firstOrNull { samePath(it.optString("path"), folder.path) }
        if (repo == null) {
            val kind = if (File(folder, ".git").exists()) "git" else "folder"
            repo = orca.call(listOf("repo", "add", "--path", folder.path, "--kind", kind), signal = input.cancellation)
                .optJSONObject("repo") ?: throw OrcaError("invalid_output", "Orca 没有返回登记的工作区")
            input.diagnostic?.event("model.delegate_workspace", JSONObject().put("registered", kind))
        }
        val id = repo.optString("id").ifBlank { throw OrcaError("invalid_output", "Orca 没有返回工作区编号") }
        return "id:$id::${repo.optString("path").ifBlank { folder.path }}".also { selector = it }
    }

    private fun agents(orca: OrcaCli, input: ModelInput) = OrcaSessions.agents(orca, input.cancellation)

    private fun sessions(orca: OrcaCli, input: ModelInput): Set<String> =
        agents(orca, input).mapNotNull { OrcaSessions.text(it, "orcaSessionId").ifBlank { null } }.toSet()

    /** A session of this assistant that appeared since [before] and whose title is this prompt's start. */
    private fun adopt(orca: OrcaCli, before: Set<String>, prompt: String, input: ModelInput): String? {
        val fresh = agents(orca, input).filter {
            val id = OrcaSessions.text(it, "orcaSessionId")
            OrcaSessions.text(it, "agent") == agent && id.isNotBlank() && id !in before
        }
        val titled = fresh.filter { val title = normalize(OrcaSessions.text(it, "title")); title.isNotEmpty() && normalize(prompt).startsWith(title.take(40)) }
        return (titled.singleOrNull() ?: fresh.singleOrNull())?.let { OrcaSessions.text(it, "orcaSessionId") }
    }

    private fun send(orca: OrcaCli, id: String, text: String, input: ModelInput): Sent {
        val body = text.take(PROMPT_CHARS)
        OrcaSessions.send(orca, "orca_session_id:$id", body, folder, input.cancellation, now = false)
        return Sent(body)
    }

    /** Polls the chat until the turn that took [sent] ends, streaming its steps as diagnostics. */
    private fun await(orca: OrcaCli, sent: Sent, input: ModelInput): String {
        val id = requireNotNull(sessionId)
        val wanted = normalize(sent.text).take(200)
        var seen = false
        var working = false
        var reported = 0
        val states = mutableMapOf<Int, String>()
        var signature = ""
        var changed = System.nanoTime()
        while (true) {
            input.cancellation.ensureActive()
            val read = try { orca.call(listOf("agent", "read", "orca_session_id:$id", "--limit", "100"), signal = input.cancellation) }
                catch (failure: OrcaError) { if (failure.code == "timeout") null else throw failure }
            if (read != null) {
                val state = read.optString("state")
                val entries = OrcaSessions.entries(read)
                val mine = entries.indexOfLast { it.optString("kind") == "message" && it.optString("role") == "user" &&
                    normalize(it.optString("text")).take(200) == wanted }
                if (mine >= 0) seen = true
                if (state == "working") working = true
                // Once the prompt scrolls out of the newest entries, everything shown belongs to this turn.
                val turn = if (mine >= 0) entries.drop(mine + 1) else if (seen) entries else emptyList()
                val now = state + "\u0000" + entries.joinToString("\u0001") { it.toString() }
                if (now != signature) { signature = now; changed = System.nanoTime() }
                if (mine >= 0) for ((index, entry) in turn.withIndex()) {
                    val step = entry.optString("state")
                    if (index >= reported || (entry.optString("kind") == "tool" && states[index] != step)) progress(entry, input)
                    states[index] = step
                    reported = maxOf(reported, index + 1)
                }
                val answer = turn.lastOrNull { it.optString("kind") == "message" && it.optString("role") == "assistant" }?.optString("text")
                if ((seen || working) && state == "done")
                    return answer?.takeIf(String::isNotBlank) ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "经 Orca 的助手结束了，但没有回复")
                // Not a result: the task stopped half way, so it comes back as a failure with the reason.
                if ((seen || working) && state in setOf("blocked", "waiting"))
                    throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "经 Orca 的助手停下来等人处理（$state），任务没有完成，请在 Orca 里查看。" +
                        (answer?.takeIf(String::isNotBlank)?.let { "助手最后说：" + it.take(600) } ?: ""))
                // A step that is still running is the assistant's work, not silence.
                if (turn.lastOrNull()?.let { it.optString("kind") == "tool" && it.optString("state") == "running" } == true)
                    changed = System.nanoTime()
            }
            if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - changed) > timing.idleMillis)
                throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE,
                    "经 Orca 的助手 ${timing.idleMillis / 1000} 秒没有进展，请在 Orca 里查看")
            pause(input.cancellation)
        }
    }

    private fun progress(entry: JSONObject, input: ModelInput) {
        val data = JSONObject().put("kind", entry.optString("kind"))
        if (entry.optString("kind") == "tool") data.put("name", entry.optString("name")).put("state", entry.optString("state"))
        else data.put("role", entry.optString("role")).put("text", entry.optString("text").take(300))
        input.diagnostic?.event("model.delegate_progress", data)
    }

    private fun pause(signal: CancelSignal) {
        val gate = java.util.concurrent.CountDownLatch(1)
        val hook = signal.onCancel { gate.countDown() }
        try { gate.await(timing.pollMillis, TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw CancellationException("interrupted") }
        finally { hook.close() }
        signal.ensureActive()
    }

    /**
     * Orca has no command that ends a chat's turn, so the running turn is steered to halt at once.
     * Best effort: if this fails the chat stays open in Orca for the person to look at.
     */
    private fun halt(orca: OrcaCli) {
        val id = sessionId ?: return
        runCatching { OrcaSessions.send(orca, "orca_session_id:$id", HALT, folder, null, now = true) }
    }

    companion object {
        // Windows limits a command line to 32767 characters.
        internal const val PROMPT_CHARS = 24_000
        private const val PREAMBLE = "Reduction handed you this task. Work directly in the current workspace folder. " +
            "When you are done, reply with a short summary of what you changed and anything a person still has to decide.\n\n"
        private const val FOLLOW_UP = "New message from Reduction about the same task:\n\n"
        private const val EARLIER = "[Earlier reply]"
        private const val HANDOVER = "Earlier sessions already worked on this task. Their replies are marked $EARLIER; " +
            "check the workspace for what they changed before you continue.\n\n"
        // Earlier replies are a summary for the next assistant, not the whole record.
        private const val EARLIER_KEPT = 4
        private const val EARLIER_CHARS = 1_500
        private const val HALT = "The task was cancelled in Reduction. End this turn now and make no further changes."

        private fun fingerprint(message: ChatMessage) = message.role.name + "\u0000" + message.content.orEmpty() +
            "\u0000" + message.toolCallId.orEmpty()

        /**
         * A new chat's first turn: the person-side messages as [render] gives them, with the last few
         * earlier replies, shortened, in their places. Without earlier replies it is [render].
         */
        internal fun handover(messages: List<ChatMessage>): String {
            val kept = messages.filter { it.role != Role.SYSTEM && (it.role != Role.ASSISTANT || !it.content.isNullOrBlank()) }
            val replies = kept.count { it.role == Role.ASSISTANT }
            if (replies == 0) return render(kept)
            var skipped = replies - EARLIER_KEPT
            val parts = mutableListOf<String>()
            if (skipped > 0) parts += "$EARLIER ($skipped older replies left out)"
            for (message in kept) {
                if (message.role != Role.ASSISTANT) { parts += render(listOf(message)); continue }
                if (skipped-- > 0) continue
                val text = message.content.orEmpty().trim()
                parts += EARLIER + "\n" + if (text.length <= EARLIER_CHARS) text else text.take(EARLIER_CHARS) + "…"
            }
            return HANDOVER + parts.joinToString("\n\n")
        }

        private fun render(messages: List<ChatMessage>): String = messages.joinToString("\n\n") { message ->
            val text = message.content.orEmpty()
            val pictures = if (message.images.isEmpty()) "" else "\n(${message.images.size} picture(s) were not passed on)"
            if (message.role == Role.TOOL) "Tool result:\n$text$pictures" else text + pictures
        }

        private fun normalize(text: String) = text.replace("\r\n", "\n").trim()

        internal fun samePath(a: String, b: String): Boolean {
            fun clean(value: String) = value.replace('\\', '/').trimEnd('/')
            val x = clean(a); val y = clean(b)
            // Windows paths compare without case.
            return if (Regex("^[A-Za-z]:").containsMatchIn(x)) x.equals(y, ignoreCase = true) else x == y
        }
    }
}
