/* Port of pinned SuperAgent app/assessment.ts and sources/admission-context.ts.
 * Copyright (c) 2026 DeepSeek Harness Team. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.core.Assessor
import com.mindtravel.reduction.plugin.harness.superagent.core.Candidate
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineForMainSession
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.reasonText
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AdmissionDirection
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.Assessment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RuleAssessment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.assessmentOutcome
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.directionAllowed
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.string
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.*
import java.util.concurrent.Executor as ContinuationExecutor

/** Source facts read around an assessment; they never confer authority. */
data class AssessmentMessage(val id: String, val from: String, val at: String, val text: String,
    val bot: Boolean = false, val deleted: Boolean = false)
data class AssessmentPart(val messages: List<AssessmentMessage>, val body: JSONObject,
    val next: String? = null, val status: String? = null)
data class AssessmentImageMessage(val id: String, val text: String)

/** Source-specific I/O replaces Commands, Agent and SourceRegistry dependencies. */
interface AssessmentThreadContext {
    val messageId: String
    fun read(part: String, cursor: String?, signal: CancelSignal): CompletionStage<AssessmentPart>
    fun images(text: String): List<String> = emptyList()
    fun image(recipient: Any, message: AssessmentImageMessage, key: String,
              signal: CancelSignal): CompletionStage<Any?>
}

interface MasterAssessorHost {
    val engine: EngineForMainSession
    val effects: Effects
    /** Same serialized workspace control executor used by Effects/Runtime. */
    val control: ContinuationExecutor
    val admissionContextTimeoutMs: Long
    val admissionContextMaxPages: Int
    fun settings(): SuperAgentSettings
    fun paused(): Boolean
    fun threadContext(trigger: Trigger): AssessmentThreadContext?
    fun deliver(requestId: String, text: String): CompletionStage<Unit>
    fun candidateCard(candidate: Candidate): CompletionStage<JSONObject>
    fun readRepository(path: String, directory: Boolean, signal: CancelSignal): CompletionStage<String>
    /** The shared upstream cards projection and Source IM word-count validator. */
    fun relatedTickets(tickets: List<Ticket>): JSONObject
    fun checkedImText(text: String): String
}

/** Strict tool schema corresponding to EvalReadSchema; absence and empty values differ. */
data class EvalRead(val triggerId: String, val resource: String, val path: String? = null,
    val messageId: String? = null, val cursor: String? = null, val imageId: String? = null, val offset: Int = 0) {
    init {
        require(triggerId.isNotEmpty()) { "trigger_id must not be empty" }
        require(resource in setOf("message", "root", "parent", "thread", "file", "directory", "image")) { "Unknown assessment resource" }
        require((resource in setOf("file", "directory")) == (path != null)) { "path is required only for file/directory. To read the source/root/parent, use resource=message/root/parent without a path." }
        require(messageId == null || resource == "message") { "message_id is only for message; use returned image_id for images." }
        require(cursor == null || resource == "thread") { "cursor is only for thread. First page: {resource:\"thread\"}." }
        require((resource == "image") == (imageId != null)) { "Images require image_id from a returned read reference. Read the thread or root first to discover their images." }
        require(offset >= 0) { "offset must not be negative" }
    }
    companion object {
        fun fromJson(value: JSONObject): EvalRead {
            val keys = value.keys().asSequence().toSet()
            require(keys.all { it in setOf("trigger_id", "resource", "path", "message_id", "cursor", "image_id", "offset") }) { "Unknown assessment read field" }
            fun text(key: String, required: Boolean = false): String? {
                if (!value.has(key)) { require(!required) { "Missing $key" }; return null }
                return value.get(key) as? String ?: error("$key must be a string")
            }
            val raw = if (value.has("offset")) value.get("offset") else 0
            require(raw is Number && raw.toDouble().isFinite() && raw.toDouble() % 1.0 == 0.0 && raw.toDouble() in 0.0..Int.MAX_VALUE.toDouble()) { "offset must be a non-negative integer" }
            return EvalRead(text("trigger_id", true)!!, text("resource", true)!!, text("path"), text("message_id"),
                text("cursor"), text("image_id"), (raw as Number).toInt())
        }
    }
}

/** Validates the assessment tool's outer schema; policy.ts owns rule/intent semantics. */
fun parseAssessment(value: JSONObject, checkedImText: (String) -> String): Assessment {
    val fields = setOf("decision", "rule_assessments", "direction", "title", "worktree_name", "scope", "intent_evidence", "acknowledgement", "reason")
    require(value.keys().asSequence().all { it in fields }) { "Unknown assessment field" }
    fun string(key: String, minimum: Int, maximum: Int, trim: Boolean = false, optional: Boolean = false, nullable: Boolean = false): String? {
        if (!value.has(key)) { require(optional) { "Missing $key" }; return null }
        if (value.isNull(key)) { require(nullable) { "$key must be a string" }; return null }
        val text = (value.get(key) as? String ?: error("$key must be a string")).let { if (trim) it.trim() else it }
        require(text.length in minimum..maximum) { "$key length must be $minimum..$maximum" }
        return text
    }
    val decision = string("decision", 1, Int.MAX_VALUE)!!
    require(decision in setOf("accept", "ignore", "unavailable")) { "Assessment decision must be accept, ignore or unavailable" }
    val rules = value.getJSONArray("rule_assessments").let { a -> (0 until a.length()).map { RuleAssessment.fromJson(a.getJSONObject(it)) } }
    require(rules.map { it.ruleId }.distinct().size == rules.size) { "Duplicate rule assessment IDs" }
    val direction = AdmissionDirection.fromJson(value.getJSONObject("direction"))
    val title = string("title", 1, 160)!!
    val scope = string("scope", 0, 1500)!!
    val reason = string("reason", 1, 500)!!
    val name = string("worktree_name", 0, 32, optional = true)
    if (name != null) require(Regex("^[a-z]+(?:-[a-z0-9]+){0,3}$").matches(name)) { "Use 1–4 short English words in lowercase kebab-case, at most 32 characters" }
    val evidence = string("intent_evidence", 1, 700, trim = true, optional = true, nullable = true)
    val acknowledgement = string("acknowledgement", 1, Int.MAX_VALUE, trim = true, optional = true, nullable = true)?.let(checkedImText)
    require(decision != "accept" || !directionAllowed(direction) || rules.none { it.matched } || !name.isNullOrEmpty()) {
        "Accepted work requires a short English worktree_name"
    }
    return Assessment(decision, rules, direction, title, scope, reason, evidence, acknowledgement, name)
}

/**
 * Candidate delivery and bounded reads for the main Session. Explicit candidates
 * still use orchestrator_route. Evaluation completion releases cached snapshots;
 * late context loads cannot repopulate a released evaluation.
 */
class MasterAssessor(private val host: MasterAssessorHost) : Assessor, AutoCloseable {
    private data class Window(val messages: List<AssessmentMessage>, val selected: Set<String>, val sourceFound: Boolean,
                              val complete: Boolean, val next: String?)
    private class Reads {
        val snapshots = mutableMapOf<String, String>()
        val images = mutableMapOf<String, AssessmentImageMessage>()
        val messages = mutableMapOf<String, String>()
        val cursors = mutableSetOf<String>()
        var context: Window? = null
        var error: String? = null
        var loading: CompletableFuture<Unit>? = null
    }
    private val lock = Any()
    private val evals = mutableMapOf<String, Reads>()
    private val lifetime = CancelSignal()
    private val timer = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "superagent-assessment-timeout").apply { isDaemon = true } }
    init {
        host.effects.handle(EffectKind.assessment, EffectOptions(limit = { if (host.paused()) 0 else 4 })) { payload, evalId ->
            val candidate = host.engine.candidate(payload.getString("triggerId"))
            if (candidate?.evalId != evalId) completed(Unit)
            else host.candidateCard(candidate).thenComposeAsync({ card ->
                val message = JSONObject().put("kind", "candidate"); merge(message, card)
                host.deliver("candidate:$evalId", jsonText(message))
            }, host.control).thenApplyAsync({ host.engine.candidateDelivered(evalId); Unit }, host.control)
        }
    }
    override fun request(candidate: Candidate) {
        host.effects.enqueue(EffectKind.assessment, candidate.evalId, JSONObject().put("triggerId", candidate.triggers.first().id))
    }
    override fun release(evalId: String) { synchronized(lock) { evals.remove(evalId) } }
    private fun live(evalId: String, trigger: Trigger) = host.engine.candidate(trigger.id)?.evalId == evalId
    private fun evalFor(triggerId: String): Pair<Candidate, Trigger> {
        val candidate = host.engine.candidate(triggerId) ?: error("No assessment is in progress for this trigger; it was already decided, timed out, or never reached assessment")
        check(candidate.strength != "explicit") { EXPLICIT }
        return candidate to candidate.triggers.first { it.id == triggerId }
    }
    private fun reads(evalId: String, trigger: Trigger): Reads {
        synchronized(lock) { evals[evalId]?.let { return it } }
        check(live(evalId, trigger)) { FINISHED }
        val source = host.threadContext(trigger)
        val created = Reads().also {
            it.messages[source?.messageId ?: ""] = trigger.text
            imageReferences(source, trigger, trigger.text, source?.messageId ?: "", it)
        }
        return synchronized(lock) { evals.getOrPut(evalId) { created } }
    }
    private fun imageReferences(source: AssessmentThreadContext?, trigger: Trigger, text: String, messageId: String, reads: Reads): List<JSONObject> =
        source?.images(text).orEmpty().map { imageKey ->
            val id = "$messageId/$imageKey"
            reads.images[id] = AssessmentImageMessage(messageId, text)
            JSONObject().put("message_id", messageId).put("image_key", imageKey).put("read",
                JSONObject().put("trigger_id", trigger.id).put("resource", "image").put("image_id", id))
        }
    private fun seed(evalId: String, trigger: Trigger, caller: CancelSignal?): CompletionStage<Unit> {
        caller?.ensureActive()
        val state = reads(evalId, trigger)
        synchronized(lock) { if (state.context != null || state.error != null) return completed(Unit) }
        val source = host.threadContext(trigger)
        if (source == null) { synchronized(lock) { state.error = NO_CONTEXT }; return completed(Unit) }
        var begin = false
        val loading = synchronized(lock) {
            state.loading ?: CompletableFuture<Unit>().also { state.loading = it; begin = true }
        }
        if (begin) host.control.execute {
            val linked = LinkedRead(caller, host.admissionContextTimeoutMs)
            val operation = attempt { admissionContext(source, linked.signal, host.admissionContextMaxPages) }
            operation.whenCompleteAsync({ context, failure ->
                linked.close()
                var thrown: Throwable? = null
                try {
                    if (failure != null) throw unwrap(failure)
                    synchronized(lock) {
                        if (evals[evalId]?.loading === loading) {
                            state.context = context
                            context.next?.takeIf { it.isNotEmpty() }?.let(state.cursors::add)
                            for (message in context.messages) if (!message.deleted) {
                                state.messages[message.id] = message.text
                                imageReferences(source, trigger, message.text, message.id, state)
                            }
                        }
                    }
                } catch (error: Throwable) {
                    try {
                        caller?.ensureActive()
                        synchronized(lock) {
                            if (evals[evalId]?.loading === loading) state.error =
                                "Thread context unavailable: ${errorText(unwrap(error)).take(300)}. Use orchestrator_eval_read before deciding based on missing context."
                        }
                    } catch (cancelled: Throwable) { thrown = cancelled }
                }
                finally { synchronized(lock) { if (evals[evalId]?.loading === loading) state.loading = null } }
                if (thrown == null) loading.complete(Unit) else loading.completeExceptionally(thrown)
            }, host.control)
        }
        return loading.thenApplyAsync({ caller?.ensureActive(); check(live(evalId, trigger)) { FINISHED }; Unit }, host.control)
    }
    private fun admissionContext(source: AssessmentThreadContext, signal: CancelSignal, maxPages: Int): CompletionStage<Window> {
        val messages = mutableListOf<AssessmentMessage>(); val seen = mutableSetOf<String>(); val cursors = mutableSetOf<String>()
        fun finish(next: String?): Window {
            val at = messages.indexOfFirst { it.id == source.messageId }
            return Window(messages.toList(), messages.withIndex().filter { it.index < 5 || at >= 0 && kotlin.math.abs(it.index - at) <= 5 }
                .map { it.value.id }.toSet(), at >= 0, next == null, next)
        }
        fun page(number: Int, cursor: String?): CompletionStage<Window> {
            if (number >= maxPages) return completed(finish(cursor))
            signal.ensureActive()
            return checked(attempt { source.read("thread", cursor, signal) }, signal).thenComposeAsync({ part ->
                for (message in part.messages) if (seen.add(message.id)) messages.add(message)
                if (part.next != null) check(cursors.add(part.next)) { "Thread pagination repeated a cursor; context is incomplete" }
                if (part.next == null || number + 1 >= maxPages) completed(finish(part.next)) else page(number + 1, part.next)
            }, host.control)
        }
        return page(0, null)
    }
    fun context(triggerId: String, signal: CancelSignal? = null): CompletionStage<JSONObject> = attempt {
        val (candidate, trigger) = evalFor(triggerId)
        seed(candidate.evalId, trigger, signal).thenApplyAsync({
            val source = host.threadContext(trigger)
            val state = synchronized(lock) { evals[candidate.evalId] }
            val loaded = synchronized(lock) { state?.context }
            fun images(id: String, text: String): JSONArray? = source?.images(text)?.takeIf { it.isNotEmpty() }?.let { keys -> JSONArray(keys.map { "$id/$it" }) }
            val thread = if (loaded == null) JSONObject().put("error", synchronized(lock) { state?.error } ?: "Call orchestrator_eval to load initial context").put("complete", false)
            else {
                val at = loaded.messages.indexOfFirst { it.id == source?.messageId }
                val messages = loaded.messages.mapIndexed { index, message ->
                    JSONObject().put("id", message.id).put("from", message.from).also { line ->
                        if (message.bot) line.put("bot", true)
                        if (message.deleted) line.put("deleted", true)
                        else if (message.id !in loaded.selected) line.put("preview", message.text.replace(Regex("\\s+"), " ").take(50))
                        else {
                            line.put("at", message.at)
                            if (index == at) line.put("trigger", true)
                            else { merge(line, cut(message.text, if (at >= 0 && kotlin.math.abs(index - at) <= 2) 1200 else 400)); images(message.id, message.text)?.let { line.put("images", it) } }
                        }
                    }
                }
                JSONObject().put("complete", loaded.complete).put("loaded_messages", loaded.messages.size).put("source_found", loaded.sourceFound)
                    .put("messages", JSONArray(messages)).also { if (!loaded.next.isNullOrEmpty()) it.put("next_cursor", loaded.next) }
            }
            val result = JSONObject().put("trigger_id", trigger.id).put("strength", candidate.strength).put("mode", host.settings().eval.mode)
                .put("source", JSONObject().put("kind", trigger.source).put("actor", trigger.actor.id).put("thread", threadKey(trigger.threads.first()))
                    .also { if (!trigger.url.isNullOrEmpty()) it.put("url", trigger.url) })
            merge(result, cut(trigger.text, 4000)); images(source?.messageId ?: "", trigger.text)?.let { result.put("images", it) }
            val others = candidate.triggers.filter { it.id != trigger.id }
            if (others.isNotEmpty()) result.put("batch", JSONArray(others.map { other ->
                JSONObject().put("trigger_id", other.id).put("actor", other.actor.id).put("at", other.at).also {
                    val part = cut(other.text, 400); merge(it, part); if (part.has("chars")) it.put("read", "trigger/${other.id}")
                }
            }))
            merge(result, host.relatedTickets(candidate.tickets))
            result.put("policy_version", candidate.policyVersion).put("thread", thread)
        }, host.control)
    }
    fun read(recipient: Any, read: EvalRead, signal: CancelSignal): CompletionStage<Any?> = attempt {
        val (candidate, trigger) = evalFor(read.triggerId)
        seed(candidate.evalId, trigger, signal).thenComposeAsync({
            val state = reads(candidate.evalId, trigger)
            val linked = LinkedRead(signal)
            val operation: CompletionStage<Any?> = attempt {
                linked.signal.ensureActive()
                val source = host.threadContext(trigger)
                if (read.resource == "image") {
                    check(read.offset == 0) { "Images are not paginated; use offset 0" }
                    val image = synchronized(lock) { state.images[read.imageId] } ?: error("Unknown image reference. Read the source/root/thread for this trigger first and copy its image read arguments.")
                    check(source != null) { NO_CONTEXT }
                    checked(source.image(recipient, image, read.imageId!!.substringAfter('/'), linked.signal), linked.signal)
                } else {
                    val cacheKey = JSONArray().put(read.resource).put(read.path ?: JSONObject.NULL).put(read.cursor ?: JSONObject.NULL).put(read.messageId ?: JSONObject.NULL).toString()
                    if (read.offset > 0) {
                        val cached = synchronized(lock) { state.snapshots[cacheKey] } ?: error("Read this resource at offset 0 first")
                        completed(textPage(read.resource, cached, read.offset))
                    } else {
                        val body: CompletionStage<String> = when (read.resource) {
                            "message" -> completed(synchronized(lock) { state.messages[read.messageId ?: source?.messageId ?: ""] }
                                ?: error("Unknown message reference. Use resource=root/parent or read the thread first; copy a returned message read call."))
                            "thread", "root", "parent" -> {
                                check(source != null) { NO_CONTEXT }
                                if (read.cursor != null) check(synchronized(lock) { read.cursor in state.cursors }) { "Unknown thread cursor. First call {resource:\"thread\"}; then copy the returned next_read exactly." }
                                checked(source.read(read.resource, read.cursor, linked.signal), linked.signal).thenApplyAsync({ part ->
                                    val references = synchronized(lock) {
                                        part.messages.filter { !it.deleted }.flatMap { message ->
                                            state.messages[message.id] = message.text
                                            imageReferences(source, trigger, message.text, message.id, state)
                                        }.also { if (!part.next.isNullOrEmpty()) state.cursors.add(part.next) }
                                    }
                                    val next = if (part.next.isNullOrEmpty()) JSONObject.NULL else JSONObject().put("trigger_id", trigger.id).put("resource", "thread").put("cursor", part.next)
                                    JSONObject().put("images", JSONArray(references)).put("next_read", next).also { merge(it, part.body) }.toString()
                                }, host.control)
                            }
                            else -> checked(host.readRepository(read.path!!, read.resource == "directory", linked.signal), linked.signal)
                        }
                        body.thenApplyAsync({ content -> synchronized(lock) { state.snapshots[cacheKey] = content }; textPage(read.resource, content, read.offset) }, host.control)
                    }
                }
            }
            operation.whenComplete { _, _ -> linked.close() }
        }, host.control)
    }
    fun decide(triggerId: String, result: JSONObject, signal: CancelSignal? = null): CompletionStage<JSONObject> =
        attempt { decide(triggerId, parseAssessment(result, host::checkedImText), signal) }
    fun decide(triggerId: String, result: Assessment, signal: CancelSignal? = null): CompletionStage<JSONObject> = attempt {
        val (candidate, _) = evalFor(triggerId)
        signal?.ensureActive()
        val converted = assessmentOutcome(result, host.settings(), candidate.strength)
        val outcome = when (converted) {
            is Outcome.Accept -> converted.copy(evalId = candidate.evalId,
                acknowledgement = converted.acknowledgement?.takeIf { it.isNotEmpty() }?.let(host::checkedImText))
            is Outcome.Ignore -> converted.copy(evalId = candidate.evalId)
            is Outcome.Unavailable -> converted.copy(evalId = candidate.evalId)
            is Outcome.Stop -> error("Assessment cannot stop a ticket")
        }
        val decision = host.engine.decide(triggerId, outcome)
        completed(JSONObject().put("state", decision.kind).put("reason", reasonText(decision.reason)).also {
            if (!decision.ticketId.isNullOrEmpty()) it.put("ticket_id", decision.ticketId)
        })
    }
    fun stop() { lifetime.cancel(); timer.shutdown() }
    override fun close() = stop()
    /** Diagnostic cache count; callers must not infer execution state from this value. */
    internal fun retainedEvaluations(): Int = synchronized(lock) { evals.size }

    private inner class LinkedRead(caller: CancelSignal?, timeoutMs: Long? = null) : AutoCloseable {
        val signal = CancelSignal()
        private val links = listOfNotNull(lifetime.onCancel(signal::cancel), caller?.onCancel(signal::cancel))
        private val timeout = if (timeoutMs == null || signal.isCancelled) null else timer.schedule(signal::cancel, timeoutMs, TimeUnit.MILLISECONDS)
        override fun close() { timeout?.cancel(false); links.forEach { it.close() } }
    }
    private fun <T> checked(stage: CompletionStage<T>, signal: CancelSignal): CompletionStage<T> {
        val result = CompletableFuture<T>()
        val registration = signal.onCancel { result.completeExceptionally(CancellationException("Assessment read cancelled")) }
        stage.whenComplete { value, failure -> if (failure == null) result.complete(value) else result.completeExceptionally(unwrap(failure)) }
        result.whenComplete { _, _ -> registration.close() }
        return result
    }
    private fun <T> attempt(work: () -> CompletionStage<T>): CompletionStage<T> = try { work() }
        catch (failure: Throwable) { CompletableFuture<T>().also { it.completeExceptionally(failure) } }
    private fun <T> completed(value: T): CompletionStage<T> = CompletableFuture.completedFuture(value)
    private fun unwrap(failure: Throwable): Throwable = if ((failure is CompletionException || failure is ExecutionException) && failure.cause != null) unwrap(failure.cause!!) else failure
    private fun errorText(failure: Throwable) = (if (failure is CancellationException) "CancellationException: " else "Error: ") + (failure.message ?: failure.javaClass.simpleName)
    private fun cut(text: String, size: Int): JSONObject = JSONObject().put("text", if (text.length <= size) text else text.take(size) + "…")
        .also { if (text.length > size) it.put("chars", text.length) }
    private fun textPage(resource: String, text: String, offset: Int): JSONObject {
        val end = minOf(text.length.toLong(), offset.toLong() + 4000).toInt()
        return JSONObject().put("resource", resource).put("offset", offset).put("total_chars", text.length)
            .put("next_offset", if (end < text.length) end else JSONObject.NULL).put("text", text.substring(minOf(offset, text.length), end))
    }
    private fun merge(target: JSONObject, source: JSONObject) { for (name in source.keys()) target.put(name, source.get(name)) }
    private companion object {
        const val FINISHED = "This assessment has finished: it was decided, timed out or restarted"
        const val EXPLICIT = "This is an explicit request, which is routed instead of assessed: use orchestrator_route with its trigger_id and kind accept, attach, stop or ignore"
        const val NO_CONTEXT = "This Source gives no Thread context; assess the Trigger's own text and the batch."
    }
}
