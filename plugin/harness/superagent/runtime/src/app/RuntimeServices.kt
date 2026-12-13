/* Native assembly of pinned app/runtime.ts services and app/sessions.ts prompt binding. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.model.validateModelCalls
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.core.runningAssignment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.mandateInstructions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.TextLimits
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationPromptPreview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationScope
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationTools
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

/** Platform facts and I/O only. The service owns no alternative task or delivery state. */
interface RuntimeServicesHost : RuntimeSettingsHost {
    val githubLogin: String
    fun checkWorkspace()
    fun environment(ticket: Ticket?): List<PromptVariable>?
    /** The worker's native host instructions and authorized repository AGENTS.md. */
    fun workerSystemPrompt(info: SessionInfo): String
    fun modelRetry(sessionId: String?): NativeData
    fun modelCatalog(signal: CancelSignal): CompletionStage<ResourceModelCatalog>
    fun feishuPageSize(): Int
    fun sourceLink(trigger: Trigger, signal: CancelSignal): CompletionStage<Map<String, String>>
    fun readGithub(resource: String, signal: CancelSignal): CompletionStage<Any?>
    fun readFeishu(ref: ResourceFeishuRef, resource: String, pageSize: Int, signal: CancelSignal): CompletionStage<Any?>
    fun readPull(number: Long, signal: CancelSignal): CompletionStage<Any>
    fun claimPull(ticketId: String, pull: Any): String?
    fun warn(message: String)
}

class RuntimeServices(private val runtime: WorkspaceRuntime, private val host: RuntimeServicesHost,
                      maxPromptChars: () -> Int = { 100_000 }) {
    val prompts = RuntimePrompts(runtime.store, maxPromptChars,
        { if (host.configured()) host.environment(null) else null }, { runtime.sources.enabled("feishu") })
    val settings = RuntimeSettings(runtime, host).also(runtime::attachSettings)
    private val pages = RuntimeTextCache(4_000_000)
    val resources = RuntimeResources(object : RuntimeResourceHost {
        override val store get() = runtime.store
        override val inbox get() = runtime.inbox
        override val prompts get() = this@RuntimeServices.prompts
        override val settings get() = this@RuntimeServices.settings
        override val pages get() = this@RuntimeServices.pages
        override val masterId get() = runtime.masterId
        override val control get() = runtime.control
        override fun checkRead(sessionId: String, ticketId: String?, signal: CancelSignal) {
            signal.ensureActive()
            val info = requireNotNull(inbox.session(sessionId)) { "Session was not registered" }
            check(scope(info).ticketId == ticketId) { "Resource belongs to another Session" }
        }
        override fun promptVersion(sessionId: String) = this@RuntimeServices.promptVersion(sessionId)
        override fun mayRead(sessionId: String, revision: Long) = this@RuntimeServices.mayRead(sessionId, revision)
        override fun promptStatus() = this@RuntimeServices.promptStatus()
        override fun modelRetry(sessionId: String?) = host.modelRetry(sessionId)
        override fun modelCatalog(signal: CancelSignal) = host.modelCatalog(signal)
        override fun sourceInstalled(source: String) = runtime.sources.kind(source) != null
        override fun feishuPageSize() = host.feishuPageSize()
        override fun sourceLink(trigger: Trigger, signal: CancelSignal) = host.sourceLink(trigger, signal)
        override fun readGithub(resource: String, signal: CancelSignal) = host.readGithub(resource, signal)
        override fun readFeishu(ref: ResourceFeishuRef, resource: String, pageSize: Int, signal: CancelSignal) =
            host.readFeishu(ref, resource, pageSize, signal)
    })

    private fun scope(info: SessionInfo): OrchestrationScope {
        runtime.lifetime.ensureActive(); host.checkWorkspace()
        check(runtime.sessions.exists(info.id) && runtime.inbox.session(info.id) == info) { "Session identity changed" }
        if (info.role == SessionRole.orchestrator) {
            check(info.id == runtime.masterId) { "Only the registered main Session may orchestrate" }
            return OrchestrationScope(info, null, null)
        }
        val ticket = runtime.store.tickets.list().singleOrNull { workerSessionId(it.id) == info.id }
            ?: throw SecurityException("No Ticket owns this Session")
        val assignment = runningAssignment(ticket)
        check(liveTicket(ticket) && assignment != null && latestAssignment(ticket)?.id == assignment.id &&
            ticket.execution?.directory == info.directory) { "Worker assignment ended or changed" }
        return OrchestrationScope(info, ticket.id, assignment.id)
    }
    private fun check(bound: OrchestrationScope, signal: CancelSignal) {
        signal.ensureActive(); check(scope(bound.session) == bound) { "Calling assignment changed" }
    }
    private fun revisions(id: String): List<Long> {
        val values = runtime.store.get(PREFIX + id) as? JSONArray ?: return emptyList()
        return (0 until values.length()).map { values.getLong(it) }
    }
    /** Called on workspace control; the last revision is the latest actual request's revision. */
    fun promptVersion(sessionId: String): PromptVersion =
        revisions(sessionId).lastOrNull()?.let(prompts::version) ?: prompts.current()
    fun mayRead(sessionId: String, revision: Long): Boolean =
        revision == promptVersion(sessionId).revision || revision in revisions(sessionId)
    fun promptStatus() = ResourcePromptStatus(prompts.current().revision, runtime.effects.pending(EffectKind.notice, "prompts"),
        runtime.store.keys(PREFIX).mapNotNull { key ->
            val id = key.removePrefix(PREFIX)
            revisions(id).lastOrNull()?.takeIf { runtime.sessions.exists(id) }?.let { ResourceSessionRevision(id, it) }
        })

    /** NativeSessions invokes this on its model worker, once for each actual request. */
    fun systemPrompt(info: SessionInfo): String = runtime.command {
        val bound = scope(info)
        val ticket = bound.ticketId?.let(runtime.store.tickets::get)
        val inherited = if (ticket == null) "" else host.workerSystemPrompt(info)
        val version = prompts.current()
        val composed = prompts.compose(version.config, info.role,
            if (ticket == null) host.environment(null) else host.environment(ticket))
        val previous = revisions(info.id)
        if (previous.lastOrNull() != version.revision)
            runtime.store.set(PREFIX + info.id, JSONArray(previous.filter { it != version.revision } + version.revision))
        val own = "[dsh-superagent prompt revision " + version.revision + "]\n" + composed + "\n" +
            (ticket?.let { mandateInstructions(it.mandate) } ?: "")
        if (inherited.isEmpty()) own else inherited + "\n\n" + own
    }.join()

    /** UI/sync callers pass their real authorization; tool callers pass their current invocation. */
    fun savePrompts(config: NativeData, baseRevision: Long, origin: String, invocation: SettingsInvocation): CompletionStage<JSONObject> =
        runtime.command {
            invocation.withCurrent {
                invocation.signal.ensureActive(); invocation.authorize(); host.checkWorkspace()
                runtime.store.atomic {
                    val saved = prompts.save(config, baseRevision, origin)
                    if (origin != "tool") runtime.notify(RuntimeNotice("prompts",
                        JSONObject().put("prompt_config_saved", saved.revision).put("effect", "next-request").put("read", "prompts/" + saved.revision),
                        "Prompt configuration saved (revision " + saved.revision + ")"))
                    saved
                }
            }
        }.thenCompose { saved ->
            runtime.effects.idle(EffectKind.notice).thenCompose { runtime.command {
                invocation.withCurrent {
                    invocation.signal.ensureActive(); invocation.authorize(); host.checkWorkspace()
                    JSONObject().put("revision", saved.revision).put("effect", "next-request")
                        .put("context_delivery", if (runtime.effects.pending(EffectKind.notice, "prompts")) "pending" else "injected")
                }
            } }
        }

    private fun services(cancellation: CancelSignal) = object : OrchestrationServices {
        override val githubLogin get() = host.githubLogin
        override fun checkSession(scope: OrchestrationScope) = check(scope, cancellation)
        override fun wordCount(text: String) = TextLimits.wordCount(text)
        override fun readResource(scope: OrchestrationScope, resource: String, offset: Long, limit: Int?, signal: CancelSignal): CompletionStage<Any?> {
            check(scope, signal); return resources.read(resource, offset, limit, scope.ticketId, signal)
        }
        private fun invocation(scope: OrchestrationScope, signal: CancelSignal) =
            SettingsInvocation(signal) { check(scope, signal); cancellation.ensureActive() }
        override fun pauseSettings(scope: OrchestrationScope, paused: Boolean) =
            settings.pause(paused, "tool", invocation(scope, cancellation))
        override fun saveSettings(scope: OrchestrationScope, block: String, value: Any?, revision: Long, signal: CancelSignal) =
            settings.save(block, value, revision, "tool", invocation(scope, signal))
        override fun syncPolicy(scope: OrchestrationScope, source: String, signal: CancelSignal): CompletionStage<List<AllowedSender>> =
            settings.sync(source, invocation(scope, signal)).thenApply { it.allowed }
        override fun previewPrompts(scope: OrchestrationScope, config: NativeData): OrchestrationPromptPreview {
            check(scope, cancellation)
            return prompts.preview(config).let { OrchestrationPromptPreview(it.scope, it.orchestrator, it.worker) }
        }
        override fun cachePromptPreview(scope: OrchestrationScope, resource: String, text: String) {
            check(scope, cancellation); pages.set(scope.session.id + ":" + resource, text)
        }
        override fun savePrompts(scope: OrchestrationScope, config: NativeData, baseRevision: Long, signal: CancelSignal) =
            this@RuntimeServices.savePrompts(config, baseRevision, "tool", invocation(scope, signal))
        override fun readPull(scope: OrchestrationScope, number: Long, signal: CancelSignal): CompletionStage<Any> {
            check(scope, signal); check(runtime.sources.kind("github") != null) { "GitHub Source is not installed" }
            return host.readPull(number, signal)
        }
        override fun claimPull(scope: OrchestrationScope, ticketId: String, pull: Any): String? {
            check(scope, cancellation); check(scope.ticketId == ticketId)
            return host.claimPull(ticketId, pull)
        }
        override fun warn(message: String) = host.warn(message)
    }

    /** Adds the native skill adapter to the unchanged upstream orchestration tool set. */
    fun tools(info: SessionInfo, cancellation: CancelSignal, onReady: ((Ticket, String) -> Unit)? = null): HarnessTools {
        val bound = runtime.command { scope(info) }.join()
        val core = OrchestrationTools(runtime, info, bound.assignmentId, cancellation, services(cancellation), onReady)
        return object : HarnessTools {
            override fun declarations(): List<ToolSpec> {
                val skills = runtime.command { check(bound, cancellation); prompts.skills(promptVersion(info.id).config).map { SUPERAGENT_SKILL_PREFIX + it.first } }.join()
                return core.declarations() + ToolSpec("skill", "Read a registered SuperAgent skill for this Session's prompt version.",
                    listOf(ToolParam("name", "Registered skill name", choices = skills)))
            }
            override fun prepare(calls: List<ToolCall>) {
                validateModelCalls(calls, declarations(), ToolRequirement.AUTO)
                core.prepare(calls.filter { it.name != "skill" })
            }
            override fun presentation(call: ToolCall) = core.presentation(call)
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                if (call.name != "skill") return core.execute(call, executionId, requestId)
                return try {
                    val value = runtime.command {
                        check(bound, cancellation)
                        val args = JSONObject(call.arguments)
                        require(args.keys().asSequence().toSet() == setOf("name")) { "Skill accepts its registered name only" }
                        val name = args.getString("name")
                        val version = promptVersion(info.id)
                        val skill = prompts.skills(version.config).singleOrNull { SUPERAGENT_SKILL_PREFIX + it.first == name }
                            ?: error("Skill is not registered for this Session's prompt version")
                        JSONObject().put("name", name).put("revision", version.revision).put("content", skill.second)
                    }.join()
                    HarnessToolResult(jsonText(value), true)
                } catch (failure: Throwable) {
                    val error = unwrap(failure)
                    HarnessToolResult(jsonText(JSONObject().put("error", error.message ?: error.javaClass.simpleName)), false,
                        if (error is java.util.concurrent.CancellationException) "cancelled" else "tool_failed")
                }
            }
        }
    }
    companion object {
        private const val PREFIX = "session-prompts:"
        private fun unwrap(error: Throwable): Throwable =
            if ((error is ExecutionException || error is CompletionException) && error.cause != null) unwrap(error.cause!!) else error
    }
}
