package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServicesHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.HttpHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http.HttpMachine
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.SetupState
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineForPeople
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletionStage

/** Binds the original management routes to the same services used by native Sessions. */
class SuperAgentRuntimeHttpHost(
    private val runtime: WorkspaceRuntime,
    private val services: RuntimeServices,
    private val native: RuntimeServicesHost,
    private val promptMaxChars: Int = 100_000
) : HttpHost {
    override val store get() = runtime.store
    override val sources get() = runtime.sources
    override val prompts get() = services.prompts
    override val settings get() = services.settings
    override val engine: EngineForPeople get() = runtime.engine
    override val ready get() = runtime.ready
    override val masterId get() = runtime.masterId
    override val machine get() = HttpMachine(runtime.config.stateDirectory.path, promptMaxChars,
        runtime.config.admissionContextMaxPages, runtime.config.admissionContextTimeoutMs, runtime.config.taskRoot.path)
    override val health get() = runtime.board.all
    // This installation has no Feishu Source or resolved AppLink cache.
    override val sourceLinks: Map<String, String> = emptyMap()
    override fun links(channel: ChannelRef) = sources.link(channel, sourceLinks)
    override fun configured() = native.configured()
    // Native model/directory readiness is exposed by runtime health. It is not a
    // resolved GitHub/Feishu Deployment, so the original nullable accounts stay absent.
    override fun setupState() = SetupState()
    override fun executorActiveCount() = runtime.executor.activeCount()
    override fun ticketEnvironment(ticket: Ticket) = native.environment(ticket).orEmpty()
    override fun checkSetup() {
        native.checkWorkspace()
        if (configured()) throw UserError("setupComplete")
        native.restart()
    }
    override fun requestPass() = runtime.passes.request()
    override fun models(): CompletionStage<Any> = native.modelCatalog(runtime.lifetime).thenApply { catalog ->
        JSONObject().put("default", catalog.default?.let(::JSONObject) ?: JSONObject.NULL)
            .put("groups", JSONArray(catalog.groups.map { group ->
                JSONObject().put("id", group.id).put("name", group.name).put("models", JSONArray(group.models))
            })).put("failures", JSONArray(catalog.failures))
    }
    override fun sessionStatus(): JSONObject = services.promptStatus().let { status ->
        JSONObject().put("revision", status.revision).put("notificationPending", status.notificationPending)
            .put("sessions", JSONArray(status.sessions.map { session ->
                JSONObject().put("sessionId", session.sessionId).put("revision", session.revision)
            }))
    }
    override fun contextDelivery(name: String): CompletionStage<String> =
        runtime.effects.idle(EffectKind.notice).thenCompose {
            runtime.command { if (runtime.effects.pending(EffectKind.notice, name)) "pending" else "injected" }
        }
    override fun savePrompts(config: NativeData, baseRevision: Long, invocation: SettingsInvocation) =
        services.savePrompts(config, baseRevision, "panel", invocation)
    override fun <T> control(invocation: SettingsInvocation, action: () -> T): CompletionStage<T> = runtime.command {
        invocation.withCurrent {
            invocation.signal.ensureActive(); invocation.authorize(); native.checkWorkspace()
            action().also { invocation.signal.ensureActive(); invocation.authorize() }
        }
    }
}
