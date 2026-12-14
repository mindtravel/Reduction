/* Port of pinned SuperAgent app/tools/{main,executor,tool}.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.tools

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.validateModelCalls
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EvalRead
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeNotice
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.parseAssessment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.preview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.reportRelay
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ticketCard
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.Reason
import com.mindtravel.reduction.plugin.harness.superagent.core.ReplyRequest
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.core.WorkerReport
import com.mindtravel.reduction.plugin.harness.superagent.core.followupOwners
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.core.reached
import com.mindtravel.reduction.plugin.harness.superagent.core.reasonText
import com.mindtravel.reduction.plugin.harness.superagent.core.runningAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.*

/** Constructed by the native session host, never from model-supplied ticket or assignment fields. */
class OrchestrationTools(
    private val runtime: WorkspaceRuntime,
    private val session: SessionInfo,
    private val assignmentId: String?,
    private val cancellation: CancelSignal,
    private val services: OrchestrationServices,
    /** Persist host evidence in the report transaction, before the relay can be read. */
    private val onReady: ((Ticket, String) -> Unit)? = null
) : HarnessTools {
    private val definitions = OrchestrationSchemas.definitions(session.role == SessionRole.worker, services.githubLogin).associateBy { it.spec.name }

    /** Harness methods run on the model worker, not the workspace control thread. */
    override fun declarations(): List<ToolSpec> = runtime.command { scope(); definitions.values.map { it.spec } }.join()
    override fun prepare(calls: List<ToolCall>) = validateModelCalls(calls, declarations(), ToolRequirement.AUTO)
    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult = try {
        require(executionId.isNotBlank() && requestId.isNotBlank()) { "A tool call needs its durable invocation identity" }
        val definition = definitions[call.name] ?: throw SecurityException("This tool does not belong to this Session role")
        // Parse once with the order-preserving JSON parser before JSONObject's shape checks.
        val ordered = PolicyJson.parse(call.arguments) as? Map<*, *> ?: error("Expected one JSON argument object")
        val arguments = JSONObject(call.arguments)
        normalize(call.name, arguments)
        OrchestrationSchemas.validate(arguments, definition.schema)
        val value = runtime.command { val bound = scope(); invoke(call.name, arguments, ordered, bound) }.thenCompose { it }.join()
        if (value is HarnessToolResult) value else HarnessToolResult(encode(value), true)
    } catch (failure: Throwable) {
        val error = unwrap(failure)
        val code = when (error) { is UserError -> error.code; is SecurityException -> "permission"; is CancellationException -> "cancelled"; else -> "tool_failed" }
        HarnessToolResult(encode(JSONObject().put("error", error.message ?: error.javaClass.simpleName)), false, code)
    }

    /** Must run on runtime control, including after an asynchronous read and immediately before commit. */
    private fun scope(): OrchestrationScope {
        cancellation.ensureActive()
        check(runtime.sessions.exists(session.id) && runtime.inbox.session(session.id) == session) { "Session identity changed or was not registered" }
        val bound = if (session.role == SessionRole.orchestrator) {
            check(session.id == runtime.masterId && assignmentId == null) { "Only the registered main Session may orchestrate" }
            OrchestrationScope(session, null, null)
        } else {
            val ticket = runtime.store.tickets.list().firstOrNull { workerSessionId(it.id) == session.id }
                ?: throw SecurityException("No Ticket owns this worker Session")
            val current = runningAssignment(ticket)
            if (assignmentId == null || !liveTicket(ticket) || latestAssignment(ticket)?.id != assignmentId || current?.id != assignmentId)
                throw UserError("assignmentEnded")
            check(session.directory == ticket.execution?.directory) { "Worker directory does not belong to this Ticket" }
            OrchestrationScope(session, ticket.id, assignmentId)
        }
        services.checkSession(bound)
        return bound
    }
    private fun invoke(name: String, args: JSONObject, ordered: Map<*, *>, bound: OrchestrationScope): CompletionStage<Any?> {
        fun ticketId() = requireNotNull(bound.ticketId) { "This operation belongs to a worker Session" }
        return when (name) {
            "orchestrator_read" -> {
                val resource = args.getString("resource"); authorizeResource(bound, resource)
                checked(services.readResource(bound, resource, args.getLong("offset"), if (args.has("limit")) args.getInt("limit") else null, cancellation), bound)
            }
            "orchestrator_route" -> {
                val stops = mutableListOf<String>()
                val result = route(args.getJSONArray("decisions"), stops)
                if (stops.isEmpty()) completed(result)
                else CompletableFuture.allOf(*stops.map { runtime.executor.whenStopped(it).toCompletableFuture() }.toTypedArray())
                    .thenApply { result }
            }
            "orchestrator_ticket_retry" -> completed(routed("Started a new assignment", runtime.engine.retryTicket(args.getString("ticket_id")).id))
            "orchestrator_ticket_request_status" -> {
                val id = args.getString("ticket_id")
                completed(routed(if (runtime.engine.requestStatus(id)) "Asked the worker for a status report" else "The worker is not waiting; nothing was sent", id))
            }
            "orchestrator_ticket_note" -> {
                wordLimit(args.getString("text"), IM_WORDS, "At most 100 words")
                val id = args.getString("ticket_id"); runtime.engine.note(id, args.getString("text"))
                completed(routed("Noted for the worker", id))
            }
            "orchestrator_trigger_requeue" -> {
                val id = args.getString("trigger_id")
                val owners = runtime.store.triggers.get(id)?.let { followupOwners(it, runtime.store) }.orEmpty()
                if (owners.isNotEmpty()) throw UserError("workerDecides", mapOf("tickets" to owners.joinToString(", ")))
                val queued = runtime.quietly { runtime.engine.reevaluate(id) }; runtime.passes.request()
                completed(JSONObject().put("queued", queued))
            }
            "orchestrator_eval" -> checked(runtime.assessor.context(args.getString("trigger_id"), cancellation), bound)
            "orchestrator_eval_read" -> checked(runtime.assessor.read(session, EvalRead.fromJson(args), cancellation), bound)
            "orchestrator_eval_decide" -> {
                val triggerId = args.getString("trigger_id")
                val result = JSONObject(args.toString()).apply { remove("trigger_id") }
                val assessment = parseAssessment(result) { text -> acknowledgement(text) }
                runtime.assessor.decide(triggerId, assessment, cancellation).thenApplyAsync({ decision ->
                    routed(decision.getString("reason"), optional(decision, "ticket_id"), decision.getString("state")) as Any?
                }, runtime.control)
            }
            "orchestrator_reply" -> {
                val reply = runtime.replyFromMain(ReplyRequest(args.getString("purpose"), args.getString("text"),
                    optional(args, "ticket_id")?.takeIf(String::isNotEmpty), optional(args, "trigger_id")?.takeIf(String::isNotEmpty),
                    optional(args, "human_action")?.takeIf(String::isNotEmpty)), fullReport = if (args.has("full_report")) args.getBoolean("full_report") else null)
                sendReplies().thenApplyAsync({ JSONObject().put("status", runtime.outbox.status(reply.id) ?: reply.status) as Any? }, runtime.control)
            }
            "orchestrator_thread_unsubscribe" -> completed(JSONObject().put("removed", runtime.quietly { runtime.engine.unsubscribe(args.getString("thread")) }).put("thread", args.getString("thread")))
            "orchestrator_settings_save" -> {
                val block = args.getString("block")
                require((block == "source") == args.has("source")) { "source names the Source instance, with block source only" }
                if (block == "pause") {
                    val value = args.getJSONObject("value")
                    require(value.opt("paused") is Boolean) { "pause needs a boolean paused field" }
                    services.pauseSettings(bound, value.getBoolean("paused")).thenApply { it as Any? }
                } else services.saveSettings(bound, if (block == "source") "source:" + args.getString("source") else block,
                    ordered["value"], args.getLong("revision"), cancellation).thenApply { saved -> JSONObject(saved.toString()).apply { remove("context_delivery") } }
            }
            "orchestrator_policy_sync" -> {
                val source = args.getString("source"); val before = runtime.store.settings().policy.sources[source]?.allowed.orEmpty()
                services.syncPolicy(bound, source, cancellation).thenApplyAsync({ after ->
                    JSONObject().put("source", source).put("allowed", after.size)
                        .put("added", JSONArray(after.filter { item -> before.none { it.id == item.id } }.map { it.name ?: it.id }))
                        .put("removed", JSONArray(before.filter { item -> after.none { it.id == item.id } }.map { it.name ?: it.id })) as Any?
                }, runtime.control)
            }
            "orchestrator_prompts_save" -> {
                val config = ordered["config"] as? Map<*, *> ?: error("Prompt config must be an object")
                @Suppress("UNCHECKED_CAST") val native = config as NativeData
                validateSkills(args.getJSONObject("config"))
                if (args.getBoolean("preview")) {
                    val preview = services.previewPrompts(bound, native)
                    val previews = listOf("orchestrator" to preview.orchestrator, "worker" to preview.worker).map { (role, text) ->
                        val resource = "prompt-preview/" + key(session.id, role, text)
                        services.cachePromptPreview(bound, resource, text)
                        JSONObject().put("role", role).put("chars", text.length).put("read", resource)
                    }
                    completed(JSONObject().put("scope", preview.scope).put("previews", JSONArray(previews)))
                } else {
                    require(args.has("baseRevision")) { "Saving needs baseRevision, the revision the configuration edits" }
                    services.savePrompts(bound, native, args.getLong("baseRevision"), cancellation).thenApply { saved -> JSONObject(saved.toString()).apply { remove("context_delivery") } }
                }
            }
            "orchestrator_ack" -> {
                val id = args.getString("trigger_id")
                val reply = runtime.engine.reply(ReplyRequest("acknowledgement", acknowledgement(args.getString("text")), ticketId(), id))
                (if (reply.status == "sent") completed(Unit) else sendReplies()).thenApplyAsync({
                    JSONObject().put("trigger_id", id).put("acknowledgement", runtime.outbox.status(reply.id) ?: JSONObject.NULL).put("reused", reply.reused) as Any?
                }, runtime.control)
            }
            "orchestrator_thread_unrelated" -> {
                runtime.engine.markUnrelated(ticketId(), args.getString("thread"), args.getString("reason"))
                completed(JSONObject().put("removed", true).put("thread", args.getString("thread")))
            }
            "orchestrator_thread_follow" -> completed(runtime.store.atomic {
                val thread = args.getString("thread"); val at = thread.indexOf(':')
                require(at >= 1 && at < thread.length - 1) { "A thread key is <source>:<id>, such as github:<number>" }
                val id = ticketId(); val reason = args.getString("reason")
                val followed = runtime.engine.followForContext(id, ThreadRef(thread.substring(0, at), thread.substring(at + 1)))
                if (followed) runtime.notify(RuntimeNotice(key("receipt", UUID.randomUUID().toString()),
                    JSONObject().put("thread_followed", JSONObject().put("ticket_id", id).put("thread", thread).put("reason", reason))
                        .put("note", "For context only: its messages reach this ticket and grant nothing."),
                    "Ticket " + id + " follows thread " + thread + " for context: " + reason))
                JSONObject().put("followed", followed).put("thread", thread)
            })
            "orchestrator_trigger_handback" -> completed(JSONObject().put("trigger_id", args.getString("trigger_id"))
                .put("queued", runtime.engine.handback(ticketId(), args.getString("trigger_id"), args.getString("reason"))))
            "orchestrator_report" -> report(args, bound)
            else -> error("Unknown orchestration tool")
        }
    }

    private fun report(args: JSONObject, bound: OrchestrationScope): CompletionStage<Any?> {
        val ticketId = requireNotNull(bound.ticketId)
        val pull = if (args.has("pr_number") && !args.isNull("pr_number")) services.readPull(bound, args.getLong("pr_number"), cancellation)
            else completed<Any?>(null)
        return pull.thenApplyAsync({ facts ->
            check(scope() == bound) { "Worker binding changed during PR read" }
            runtime.store.atomic {
                if (facts != null) services.claimPull(bound, ticketId, facts)?.let { error(it) }
                val report = WorkerReport(args.getString("state"), args.getString("summary"), optional(args, "human_action"), args.has("human_action"),
                    optional(args, "question_for_trigger_id")?.takeIf(String::isNotEmpty), optional(args, "reply_to_trigger_id")?.takeIf(String::isNotEmpty))
                val reported = runtime.store.tickets.get(ticketId)?.let(::runningAssignment)?.id
                val updated = runtime.engine.report(ticketId, report)
                // Only this report's own retry suppresses the relay. Earlier retries must not
                // swallow the relay of a later ready report on the same ticket.
                val retried = updated.assignments.any { it.id == reported && it.endedReason == "autoRetry" }
                val relay = if (retried) null else reportRelay(updated, report)
                if (relay?.ready == true) onReady?.invoke(updated, relay.id)
                if (relay != null) runtime.relay(relay)
                val receipt=JSONObject().put("reported", true).put("notification", if (relay == null) "internal_only" else "orchestrator")
                    .also { result -> updated.attention?.let { result.put("attention", it.toJson()) } }
                if (updated.ended?.by=="executor")
                    HarnessToolResult(encode(receipt),true,completion=report.summary)
                else receipt
            } as Any?
        }, runtime.control)
    }
    private fun route(items: JSONArray, stops: MutableList<String>): JSONObject {
        val decided = linkedMapOf<String, String>()
        val results = (0 until items.length()).map { index ->
            val item = items.getJSONObject(index); val id = item.getString("trigger_id"); val kind = item.getString("kind")
            val result = JSONObject().put("trigger_id", id).put("kind", kind)
            try {
                val invalid = invalidRoute(item)
                if (invalid != null) {
                    result.put("refused", invalid)
                    return@map result
                }
                scope()
                if (kind == "ignore" && id in decided) result.put("refused", "Decided in this call with " + decided[id] + ", whose Decision took its batch")
                else if (kind == "attach") {
                    val ticket = runtime.quietly { runtime.engine.attach(item.getString("ticket_id"), id, optional(item, "note")) }
                    result.put("reason", "Attached: the ticket follows the trigger's thread and receives the trigger").put("ticket", ticketCard(ticket))
                } else {
                    val before = runtime.store.triggers.disposition(id)?.decisionId
                    val outcome = when (kind) {
                        "accept" -> Outcome.Accept(item.getString("title"), item.getString("title"), AssessmentReason.Structured(Reason("explicitRouted")),
                            item.getString("acknowledgement"), name = item.getString("worktree_name"), note = optional(item, "note")?.takeIf(String::isNotEmpty))
                        "stop" -> Outcome.Stop(item.getString("ticket_id"), optional(item, "reason")?.takeIf(String::isNotEmpty)?.let(AssessmentReason::Words)
                            ?: AssessmentReason.Structured(Reason("humanStop")))
                        else -> Outcome.Ignore(AssessmentReason.Words(item.getString("reason")))
                    }
                    val decision = runtime.engine.decide(id, outcome)
                    if (kind == "accept" && (decision.kind != "accept" || decision.ticketId == null)) result.put("refused", "Ticket was not created: " + reasonText(decision.reason))
                    else {
                        val stopId = decision.ticketId
                        if (kind == "stop" && decision.kind == "stop" && stopId != null) stops.add(stopId)
                        val existing = kind == "accept" && decision.id == before
                        if (!existing) decision.triggerIds.forEach { decided.putIfAbsent(it, id) }
                        result.put("decision", decision.kind).put("reason", if (existing) "Already accepted as " + decision.ticketId + "; title and acknowledgement unchanged" else reasonText(decision.reason))
                        decision.ticketId?.let(runtime.store.tickets::get)?.let { result.put("ticket", ticketCard(it)) }
                    }
                }
            } catch (error: Throwable) {
                val failure = unwrap(error)
                if (failure is UserError) result.put("refused", failure.message) else {
                    services.warn("dsh-superagent could not route trigger " + id + ": " + failure)
                    result.put("refused", "Not recorded: " + (failure.message ?: failure.toString()) + "; retry this item")
                }
            }
            result
        }
        runtime.passes.request()
        return JSONObject().put("results", JSONArray(results))
    }
    private fun invalidRoute(item: JSONObject): String? {
        val kind = item.getString("kind")
        val required = when (kind) { "accept" -> setOf("title", "worktree_name", "acknowledgement"); "attach", "stop" -> setOf("ticket_id"); else -> setOf("reason") }
        val reads = required + when (kind) { "accept", "attach" -> setOf("note"); "stop" -> setOf("reason"); else -> emptySet() }
        for (field in listOf("ticket_id", "title", "worktree_name", "acknowledgement", "note", "reason")) {
            if (field !in reads) continue
            val value = optional(item, field)
            if (value == null || value.trim().isEmpty()) { if (field in required) return kind + " needs " + field; continue }
            val problem = when (field) {
                "title" -> if (value.length > 200) "at most 200 characters" else null
                "worktree_name" -> if (value.length > 32 || !Regex("^[a-z]+(?:-[a-z0-9]+){0,3}$").matches(value)) "Use 1–4 short English words in lowercase kebab-case, at most 32 characters" else null
                "acknowledgement" -> if (services.wordCount(value.trim()) > IM_WORDS) "An acknowledgement has at most 100 words (Chinese uses word segmentation); write one short sentence." else null
                "note" -> if (services.wordCount(value.trim()) > NOTE_WORDS) "Routing note must not exceed 30 words (Chinese uses word segmentation). Shorten it; do not split it across deliveries." else null
                "reason" -> if (value.length > 500) "at most 500 characters" else null
                else -> null
            }
            if (problem != null) return field + ": " + problem
        }
        return null
    }
    private fun routed(reason: String, ticketId: String?, decision: String? = null): JSONObject {
        runtime.passes.request()
        return JSONObject().put("reason", reason).also { result ->
            if (decision != null) result.put("decision", decision)
            ticketId?.let(runtime.store.tickets::get)?.let { result.put("ticket", ticketCard(it)) }
        }
    }
    private fun sendReplies(): CompletionStage<*> { runtime.effects.kick(); return runtime.outbox.sent() }
    private fun <T> checked(stage: CompletionStage<T>, bound: OrchestrationScope): CompletionStage<Any?> = stage.thenApplyAsync({ value ->
        check(scope() == bound) { "Session binding changed during resource read" }; value as Any?
    }, runtime.control)
    private fun authorizeResource(bound: OrchestrationScope, resource: String) {
        val id = bound.ticketId ?: return
        val ticket = runtime.store.tickets.get(id) ?: throw UserError("unknownTicket")
        fun trigger(triggerId: String) {
            val found = runtime.store.triggers.get(triggerId) ?: throw UserError("unknownTrigger")
            if (!reached(ticket, found, runtime.store.threads::get) && found.id !in ticket.origin.triggerIds &&
                found.threads.none { ref -> ticket.follows.orEmpty().any { it.thread == threadKey(ref) } }) throw UserError("notReached")
        }
        when {
            resource.startsWith("ticket/") -> require(resource.substringAfter("ticket/").substringBefore('/') == id) { "This resource belongs to another Ticket" }
            resource.startsWith("trigger/") -> trigger(resource.substringAfter("trigger/"))
            resource.startsWith("feishu/") -> trigger(resource.substringAfter("feishu/").substringBefore('/'))
            resource.startsWith("thread/") -> {
                val key = resource.substringAfter("thread/"); val thread = runtime.store.threads.get(key)
                require(thread != null && (id in thread.subscriptions || ticket.follows.orEmpty().any { it.thread == key })) { "Unknown or inaccessible thread" }
            }
            resource.startsWith("prompts/") -> require(resource.substringAfter("prompts/").let { it == "current" || Regex("[0-9]+").matches(it) }) { "Unknown or inaccessible prompt version" }
            resource.startsWith("github/") -> Unit
            else -> throw SecurityException("This resource belongs to the main Session")
        }
    }
    private fun acknowledgement(text: String): String {
        val value = text.trim(); require(value.isNotEmpty()) { "An acknowledgement needs text" }
        wordLimit(value, IM_WORDS, "An acknowledgement has at most 100 words (Chinese uses word segmentation); write one short sentence.")
        return value
    }
    private fun wordLimit(text: String, limit: Int, message: String) { require(services.wordCount(text) <= limit) { message } }
    private fun validateSkills(config: JSONObject) {
        for (name in config.getJSONObject("skills").keys().asSequence()) require(Regex("^[a-z][a-z0-9-]*$").matches(name) && name !in setOf("feishu", "github")) { "Invalid or built-in skill name" }
    }
    private fun normalize(name: String, args: JSONObject) {
        fun trim(target: JSONObject, field: String) { (target.opt(field) as? String)?.let { target.put(field, it.trim()) } }
        when (name) {
            "orchestrator_ack", "orchestrator_ticket_note" -> trim(args, "text")
            "orchestrator_report", "orchestrator_reply" -> trim(args, "human_action")
            "orchestrator_thread_follow", "orchestrator_thread_unrelated", "orchestrator_trigger_handback" -> trim(args, "reason")
            "orchestrator_eval_decide" -> {
                trim(args, "intent_evidence"); trim(args, "acknowledgement")
                args.optJSONObject("direction")?.let { trim(it, "evidence") }
                args.optJSONArray("rule_assessments")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { trim(it, "reason") } }
            }
        }
    }
    private fun optional(args: JSONObject, field: String): String? = if (!args.has(field) || args.isNull(field)) null else args.getString(field)
    private fun encode(value: Any?): String = jsonText(value)
    private fun unwrap(error: Throwable): Throwable = if ((error is CompletionException || error is ExecutionException) && error.cause != null) unwrap(error.cause!!) else error
    private fun <T> completed(value: T): CompletionStage<T> = CompletableFuture.completedFuture(value)
    companion object {
        const val IM_WORDS = 100; const val NOTE_WORDS = 30

        /**
         * The orchestration tools the engine itself gives a role. Each is scoped by this class to
         * the Session's own ticket, so the ticket grant only has to name host tools.
         */
        fun roleToolNames(worker: Boolean): Set<String> =
            OrchestrationSchemas.definitions(worker, "").mapTo(linkedSetOf()) { it.spec.name }
    }
}
