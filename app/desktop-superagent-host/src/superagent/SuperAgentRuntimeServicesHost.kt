package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceFeishuRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelCatalog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelProvider
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServicesHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/**
 * Native Assistant-only Source installation. Model selection and catalogue use
 * the same configured native host that actually opens the model; no remote probe
 * or account success is inferred from the local catalogue.
 */
class SuperAgentRuntimeServicesHost(
    private val runtime: WorkspaceRuntime,
    private val workspace: BoundWorkspaceHost,
    private val workerPrompt: (SessionInfo) -> String,
    private val validateSetup: (SuperAgentSettings, CancelSignal) -> CompletionStage<Unit>,
    private val applyBlockedCommands: (List<String>, CancelSignal) -> CompletionStage<Unit>,
    private val restartRuntime: () -> Unit,
    private val labelOrder: (String, String) -> Int,
    private val warning: (String) -> Unit
) : RuntimeServicesHost {
    override val githubLogin = ""
    override fun configured() = workspace.configured()
    override fun checkWorkspace() = workspace.checkWorkspace(runtime.config.workspace)
    override fun environment(ticket: Ticket?) = workspace.publicEnvironment(runtime, ticket)
    override fun workerSystemPrompt(info: SessionInfo): String { checkWorkspace(); return workerPrompt(info) }
    override fun modelRetry(sessionId: String?): NativeData {
        if (sessionId == null || !runtime.sessions.running(sessionId)) return emptyMap()
        return buildMap {
            runtime.inbox.state(sessionId, "model-retry")?.let { put("model_retry", JSONObject(it).toMap()) }
            runtime.sessions.progress(sessionId)?.let { put("progress", it.toMap()) }
        }
    }
    override fun modelCatalog(signal: CancelSignal): CompletionStage<ResourceModelCatalog> = checked(signal) {
        val view = workspace.modelsView()
        val models = view.getJSONArray("models").let { rows -> (0 until rows.length()).map { rows.getJSONObject(it) } }
        val groups = models.groupBy { it.getString("provider") }.map { (id, rows) ->
            ResourceModelProvider(id, id, rows.map { row -> LinkedHashMap(row.toMap()).apply {
                put("id", row.getString("model")); put("name", row.getString("model"))
            } })
        }
        // Reduction has independent defaults for both roles; do not invent a common default.
        val defaults: NativeData = linkedMapOf("scope" to view.getString("scope"), "probed" to false,
            "exhaustive" to false, "availabilityMeaning" to view.getString("availabilityMeaning"),
            "orchestrator" to models.singleOrNull { it.getString("role") == "orchestrator" && it.getBoolean("roleDefault") }?.toMap(),
            "worker" to models.singleOrNull { it.getString("role") == "worker" && it.getBoolean("roleDefault") }?.toMap())
        val failures = view.getJSONArray("unavailableConfigurations").let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it).toMap() }
        }
        ResourceModelCatalog(defaults, groups, failures)
    }
    override fun validateRoleModel(role: SessionRole, candidate: RoleModel, signal: CancelSignal): CompletionStage<Unit> =
        checked(signal) { workspace.validateRoleModel(runtime, role, candidate) }
    override fun checkAccounts(block: String, candidate: SuperAgentSettings, signal: CancelSignal): CompletionStage<Unit> {
        signal.ensureActive(); checkWorkspace()
        // This host registers only Assistant. Any future account Source needs its
        // own actual setup adapter before it can pass a source-account check.
        check(candidate.sources.keys.all { it == "assistant" }) { "An external Source needs its native account adapter" }
        return validateSetup(candidate, signal)
    }
    override fun blockCommands(blocked: List<String>, signal: CancelSignal): CompletionStage<Unit> {
        signal.ensureActive(); checkWorkspace(); return applyBlockedCommands(blocked, signal)
    }
    override fun restart() = restartRuntime()
    override fun compareLabels(first: String, second: String) = labelOrder(first, second)
    override fun sourceLink(trigger: Trigger, signal: CancelSignal): CompletionStage<Map<String, String>> {
        signal.ensureActive(); checkWorkspace()
        return workspace.sourceLink(trigger).thenApply { result -> signal.ensureActive(); checkWorkspace(); result }
    }
    override fun feishuPageSize(): Int = throw IllegalStateException("Feishu Source is not installed")
    override fun readGithub(resource: String, signal: CancelSignal): CompletionStage<Any?> = unavailable("GitHub", signal)
    override fun readFeishu(ref: ResourceFeishuRef, resource: String, pageSize: Int, signal: CancelSignal): CompletionStage<Any?> = unavailable("Feishu", signal)
    override fun readPull(number: Long, signal: CancelSignal): CompletionStage<Any> = unavailable("GitHub", signal)
    override fun claimPull(ticketId: String, pull: Any): String? = throw IllegalStateException("GitHub Source is not installed")
    override fun warn(message: String) = warning(message)
    private fun <T> checked(signal: CancelSignal, action: () -> T): CompletionStage<T> = try {
        signal.ensureActive(); checkWorkspace()
        val result = action()
        signal.ensureActive(); checkWorkspace()
        CompletableFuture.completedFuture(result)
    } catch (failure: Throwable) { CompletableFuture.failedFuture(failure) }
    private fun <T> unavailable(source: String, signal: CancelSignal): CompletionStage<T> =
        checked(signal) { throw IllegalStateException(source + " Source is not installed") }
}
