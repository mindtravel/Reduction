package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.services.RoleModelSelector
import com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.LocalModelCatalog
import com.mindtravel.reduction.runtime.model.LocalModelCatalogs
import com.mindtravel.reduction.runtime.model.ModelSelections
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.model.ToolLifetime
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.lifecycle.model.SelectingModelSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.ticketOfSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class WorkspaceRoleModels(
    private val roles: () -> RoleModels,
    private val selector: RoleModelSelector,
    private val gateway: ChatGateway,
    private val diagnostic: (SessionInfo) -> DiagnosticSpan,
    observe: (SessionInfo?, String, JSONObject) -> Unit,
    private val failures: HostFailures = HostFailures(),
    private val localModels: LocalModelCatalogs,
    secrets: ModelSecrets = ModelSecrets(),
    /** The folder a worker's ticket works in; only programs that run whole tasks need it. */
    private val workDirectory: (WorkspaceRuntime, SessionInfo) -> File? = { _, _ -> null },
    /** The ticket a worker session belongs to; null for the main session. */
    private val ticketOf: (WorkspaceRuntime, SessionInfo) -> Ticket? = { _, _ -> null },
    /** The executor id the ticket's primary workspace names as its default, if any. */
    private val workspaceDefault: (Ticket) -> String? = { null },
) {
    constructor(
        roles: () -> RoleModels, selector: RoleModelSelector, gateway: ChatGateway,
        diagnostic: (SessionInfo) -> DiagnosticSpan, observe: (SessionInfo?, String, JSONObject) -> Unit,
        failures: HostFailures = HostFailures(), localModels: LocalModelCatalog, secrets: ModelSecrets = ModelSecrets(),
    ) : this(roles, selector, gateway, diagnostic, observe, failures, LocalModelCatalogs(localModels), secrets)

    private val diagnostics = WorkspaceModelDiagnostics(roles, observe, secrets)

    private fun configuredRole(role: SessionRole): RoleModelProfile = roles().let {
        if (role == SessionRole.orchestrator) it.assistant else it.worker
    }

    private fun selected(runtime: WorkspaceRuntime?, role: SessionRole): RoleModelProfile {
        val override = runtime?.store?.settings()?.let { if (role == SessionRole.orchestrator) it.eval.model else it.executor.model }
        return resolve(role,override)
    }

    /** A worker runs on its ticket's executor; every other session on its role's model. */
    private fun selected(runtime: WorkspaceRuntime, info: SessionInfo): RoleModelProfile =
        (if (info.role == SessionRole.worker) ticketOf(runtime, info) else null)
            ?.let { ticket -> executorOf(runtime, ticket).let { executor ->
                // The configured worker itself needs no selection; its own profile already carries its settings.
                configuredRole(SessionRole.worker).takeIf { it.plugin == executor.provider && it.model() == executor.model &&
                    executor.reasoningEffort == null } ?: resolve(SessionRole.worker, executor) } } ?: selected(runtime, info.role)

    /**
     * Who does the ticket. The first time it is asked, the ticket's own choice is fixed: its primary
     * workspace's default, else the executor the settings name now. From then on only the person's
     * hand-over changes it, never a later settings edit.
     */
    fun executorOf(runtime: WorkspaceRuntime, ticket: Ticket): RoleModel = runtime.store.atomic {
        runtime.store.ticketExecutor(ticket.id) ?: (workspaceDefault(ticket)?.let(::parseExecutor) ?: currentExecutor(runtime))
            .also { runtime.store.saveTicketExecutor(ticket.id, it) }
    }

    /** The executor the settings name now: the workspace block's choice, else the worker model. */
    private fun currentExecutor(runtime: WorkspaceRuntime): RoleModel =
        runtime.store.settings().executor.model ?: configuredRole(SessionRole.worker).let { RoleModel(it.plugin, it.model()) }

    /**
     * The executors a ticket can be given: every worker model that is ready here. The settings, the
     * task panel and the main session's dispatch tool all offer this one list.
     */
    fun executors(): List<ExecutorChoice> {
        val labels = HashMap<String, String>()
        for (local in localModels.catalogs) local.choices().let { choices ->
            for (i in 0 until choices.length()) choices.getJSONObject(i).let { option ->
                option.optString("label").takeIf(String::isNotBlank)?.let { labels[executorId(RoleModel(local.provider, option.getString("model")))] = it }
            }
        }
        val rows = catalog(null).getJSONArray("models")
        return (0 until rows.length()).map(rows::getJSONObject)
            .filter { it.optString("role") == SessionRole.worker.name && it.optBoolean("localReady") && it.optBoolean("available", true) &&
                it.optString("model").isNotBlank() }
            .map { RoleModel(it.optString("profile").ifBlank { it.getString("provider") }, it.getString("model")) }
            .distinct().map { ExecutorChoice(executorId(it), labels[executorId(it)] ?: it.model, it) }
    }

    private fun resolve(role: SessionRole, override: RoleModel?): RoleModelProfile {
        localModels.selected(override?.provider)?.takeIf { usable(it, role) }?.let {
            return it.profile(override?.provider,override?.model,override?.reasoningEffort)
        }
        val current = configuredRole(role)
        require(localModels.of(current.plugin) == null) { "本机订阅需要在工作区单独启用" }
        return override?.let { selector.select(current, it.provider, it.model, it.reasoningEffort) } ?: current
    }

    // A whole-task program never calls host tools, so the orchestrator, which must, cannot use it.
    private fun usable(catalog: LocalModelCatalog, role: SessionRole) =
        !catalog.runsWholeTask || role == SessionRole.worker

    /** The role's program does the whole task itself; host-side helper calls must not reach it. */
    fun runsWholeTask(runtime: WorkspaceRuntime, info: SessionInfo) =
        localModels.of(selected(runtime, info).plugin)?.runsWholeTask == true

    fun configured(runtime: WorkspaceRuntime?) = configurationProblem(runtime) == null

    /** One role source; the settings page takes its extra flags, the paired phone takes public roles. */
    fun status(runtime: WorkspaceRuntime): JSONObject {
        val roles = JSONObject()
        val flags = JSONObject()
        for ((key, role) in listOf("assistant" to SessionRole.orchestrator, "worker" to SessionRole.worker)) {
            val (override, revision) = runtime.store.atomic {
                val settings = runtime.store.settings()
                if (role == SessionRole.orchestrator) settings.eval.model to runtime.store.blockRevision("eval")
                else settings.executor.model to runtime.store.blockRevision("executor")
            }
            val profile = resolve(role, override)
            val local = localModels.of(profile.plugin)
            val localReason = local?.unavailableReason().orEmpty()
            roles.put(key, JSONObject().put("provider", profile.plugin).put("model", profile.model())
                .put("configured", if (local != null) local.installed && localReason.isEmpty() else !profile.missingApi())
                .put("capabilities", (local?.capabilities(profile.model()) ?:
                    ModelSelections.capabilities(profile.plugin, profile.model(), profile.api()?.baseUrl.orEmpty())).toJson())
                .put("reason", localReason)
                .put("revision", revision))
            flags.put(key, JSONObject().put("locked", localModels.locked != null).put("override", local != null || override != null))
        }
        return JSONObject().put("roles", roles).put("settings", flags)
    }

    /**
     * The role models a beta chat cannot start without, named for the person. The runtime stays
     * paused while either is missing, so no master session exists and a turn would otherwise
     * fail with an internal "Session not found" instead of saying what to fix.
     */
    fun configurationProblem(runtime: WorkspaceRuntime?): String? {
        val missing = listOf(
            SessionRole.orchestrator to "助手",
            SessionRole.worker to "执行者",
        ).filter { (role, _) ->
            val profile = selected(runtime, role)
            val local = localModels.of(profile.plugin)
            if (local != null) {
                if (!local.installed) return local.unavailable
                val reason = local.unavailableReason()
                if (reason.isNotBlank()) return reason
                false
            } else profile.missingApi()
        }
        if (missing.isEmpty()) return null
        return "未配置${missing.joinToString("和") { it.second }}的模型，请在设置中填写后再试。"
    }

    fun validate(role: SessionRole, candidate: RoleModel) {
        localModels.selected(candidate.provider)?.let {
            require(usable(it, role)) { "这个本机助手只能担任执行者" }
            return it.validate(candidate.provider,candidate.model,candidate.reasoningEffort)
        }
        val selected = selector.select(configuredRole(role), candidate.provider, candidate.model, candidate.reasoningEffort)
        check(!selected.missingApi()) { "Workspace model is not configured: " + ModelProfileResolver.resolve(selected).reason }
    }

    fun catalog(provider: String?): JSONObject = roles().let {
        selector.catalog(linkedMapOf("orchestrator" to it.assistant, "worker" to it.worker), provider).apply {
            val locked = localModels.locked
            if (locked != null) {
                put("providers",JSONArray()).put("models",JSONArray()).put("unavailableConfigurations",JSONArray())
                put("available",false).put("reason",if (locked.installed) "workspace_locked" else "not_installed")
            }
            var described = false
            for (local in localModels.catalogs) {
                if (locked != null && local !== locked) continue
                if (!local.installed || (provider != null && provider != local.provider)) continue
                val unavailable = local.unavailableReason()
                if (!described) put("known",true).put("available",unavailable.isEmpty()).put("reason",unavailable)
                described = true
                getJSONArray("providers").put(JSONObject().put("id",local.provider).put("adapter","stdio"))
                val options = local.choices()
                for (role in SessionRole.entries) for (i in 0 until options.length()) {
                    if (!usable(local, role)) continue
                    val option = options.getJSONObject(i)
                    getJSONArray("models").put(JSONObject().put("role",role.name).put("provider",local.provider)
                        .put("profile",local.provider).put("model",option.getString("model"))
                        .put("capabilities",option.getJSONObject("capabilities"))
                        .put("available",option.opt("available") ?: true).put("reason",option.optString("reason"))
                        .put("source","local_cli").put("localReady",true).put("roleDefault",local.locked && i==0))
                }
            }
        }
    }

    fun failureDetail(failure: Throwable) = diagnostics.failureDetail(failure)
    fun modelRequest(info: SessionInfo, input: ModelInput) = diagnostics.modelRequest(info, input)

    fun open(runtime: WorkspaceRuntime, info: SessionInfo, checkActive: () -> Unit): ModelSession =
        openSelected(runtime, info, checkActive) { model, context ->
            object : ModelSession by model {
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    try {
                        model.stream(input.copy(diagnostic = context), emit)
                    } catch (failure: Throwable) {
                        val ticketId = if (info.role == SessionRole.worker) ticketOfSession(info.id) else null
                        if (ticketId == null) throw failure
                        throw failures.model(runtime, ticketId, failure, diagnostics.failureDetail(failure))
                    }
                }
            }
        }

    /** Background picture summaries report failures as diagnostics only, never as a ticket failure. */
    fun openForSummary(runtime: WorkspaceRuntime, info: SessionInfo, checkActive: () -> Unit): ModelSession =
        openSelected(runtime, info, checkActive) { model, context ->
            object : ModelSession by model {
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    model.stream(input.copy(diagnostic = context), emit)
                }
            }
        }

    private fun openSelected(runtime: WorkspaceRuntime, info: SessionInfo, checkActive: () -> Unit,
                             wrap: (ModelSession, DiagnosticSpan) -> ModelSession): ModelSession =
        SelectingModelSession({ selected(runtime, info) }, { selected ->
            val context = diagnostic(info)
            val local = localModels.of(selected.plugin)
            val model = if (local != null) {
                local.open(selected.model(), if (local.runsWholeTask) workDirectory(runtime, info) else null, local.effort(selected))
            } else {
                check(!selected.missingApi()) { "Role model is not configured: " + ModelProfileResolver.resolve(selected).reason }
                val api = selected.api()
                diagnostics.register(api?.key.orEmpty(), context)
                val request = ChatRequest(api?.key.orEmpty(), selected.model(), emptyList(), emptyList(), modelPlugin = selected.plugin,
                    apiBase = api?.baseUrl.orEmpty(), toolLifetime = ToolLifetime.Run(),
                    pluginOptions = api?.pluginOptions ?: ModelPluginOptions(),
                    endpoint = api?.endpoint ?: com.mindtravel.reduction.runtime.api.settings.ModelEndpoint(), diagnostic = context)
                gateway.openModelSession(request)
            }
            wrap(model, context)
        }, checkActive)
}

/** One executor a ticket can be given; [id] is how the settings, the task panel and the dispatch tool name it. */
data class ExecutorChoice(val id: String, val label: String, val executor: RoleModel)

fun executorId(executor: RoleModel): String = executor.provider + "/" + executor.model

/** The executor an id names; null for text that names none. The model part may itself contain a slash. */
fun parseExecutor(id: String): RoleModel? {
    val cut = id.indexOf('/')
    if (cut <= 0 || cut == id.length - 1) return null
    return RoleModel(id.substring(0, cut), id.substring(cut + 1))
}
