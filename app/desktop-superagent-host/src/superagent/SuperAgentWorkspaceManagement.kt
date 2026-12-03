/* Native panel transport and views for pinned SuperAgent app/http.ts and views/settings.ts.
 * Settings/Prompts remain owned by the existing runtime services. Upstream MIT license is bundled.
 */
package com.mindtravel.reduction.plugin.harness.superagent.desktop

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptConflict
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelCatalog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServicesHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SUPERAGENT_SKILL_PREFIX
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsAuthority
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsConflict
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.TEAM_PROMPT_SECTIONS
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.builtInBase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.builtInParts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.defaultPrompts
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyVersion
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.*

/** This is a native management port, not a model tool. Origin is fixed by this trusted caller. */
class SuperAgentWorkspaceManagement(
    private val runtime: WorkspaceRuntime,
    private val services: RuntimeServices,
    private val host: RuntimeServicesHost
) {
    fun execute(request: JSONObject, signal: CancelSignal, authority: SettingsAuthority): CompletionStage<JSONObject> {
        val body = try { JSONObject(request.toString()).also(::validateRequest) }
        catch (failure: Throwable) { return CompletableFuture.completedFuture(envelope(request).put("error",failureView(failure,false))) }
        val action = body.getString("action")
        val mutation = action in setOf("settings_save","pause","prompts_save")
        val active = CancelSignal()
        val links = listOf(signal.onCancel(active::cancel),runtime.lifetime.onCancel(active::cancel))
        val invocation = SettingsInvocation(active,authority) {
            active.ensureActive(); runtime.lifetime.ensureActive()
            if (body.getString("workspaceId") != runtime.config.workspace.id ||
                body.getString("workspaceBinding") != runtime.config.workspace.bindingId) throw SecurityException("Workspace scope changed")
            try { host.checkWorkspace() } catch (failure: Throwable) { throw SecurityException("Workspace authorization changed",failure) }
        }
        fun <T> current(read: () -> T): CompletableFuture<T> = runtime.command {
            active.ensureActive()
            var entered = false
            try {
                invocation.withCurrent {
                    entered = true; invocation.authorize()
                    val value = read()
                    invocation.authorize(); value
                }
            } catch (failure: Throwable) {
                if (!entered && failure !is CancellationException) throw SecurityException("Management authority changed",failure)
                throw failure
            }
        }
        val operation: CompletableFuture<JSONObject> = current { Unit }.thenCompose {
            when (action) {
                "read","models" -> current { host.modelCatalog(active) }.thenCompose { it }.thenCompose { catalog -> current {
                    JSONObject().put("models",catalogView(catalog)).also { if (action == "read") {
                        it.put("settings",settingsView()).put("prompts",promptsView())
                    } }
                } }
                "settings_save" -> current {
                    services.settings.save(body.getString("block"),body.getJSONObject("value").toMap(),integer(body,"revision"),"panel",invocation)
                }.thenCompose { it }.thenCompose { saved -> current {
                    JSONObject(saved.toString()).put("block",services.settings.block(body.getString("block"))).put("settings",settingsView())
                } }
                "pause" -> current { services.settings.pause(body.getBoolean("paused"),"panel",invocation) }
                    .thenCompose { it }.thenCompose { saved -> current {
                        JSONObject(saved.toString()).put("block",services.settings.block("pause")).put("settings",settingsView())
                    } }
                "prompts_read" -> current { JSONObject().put("prompts",promptsView(optionalInteger(body,"revision"),optionalInteger(body,"offset") ?: 0)) }
                "prompts_preview" -> current { JSONObject().put("preview",services.prompts.preview(body.getJSONObject("config").toMap()).toJson()) }
                "prompts_save" -> current {
                    services.savePrompts(body.getJSONObject("config").toMap(),integer(body,"baseRevision"),"panel",invocation)
                }.thenCompose { it }.thenCompose { saved -> current { JSONObject(saved.toString()).put("prompts",promptsView()) } }
                else -> CompletableFuture.failedFuture(IllegalArgumentException("Unknown management action"))
            }
        }
        val result = operation.handle { value,failure -> value to failure?.let(::unwrap) }.thenCompose { (value,failure) ->
            current {
                val response = envelope(body)
                if (failure == null) value.keys().forEach { response.put(it,value.get(it)) }
                else {
                    response.put("error",failureView(failure,mutation))
                    // A readback observes committed state, including a failure after the original transaction.
                    if (failure is SettingsConflict || failure is PromptConflict || failure !is UserError && failure !is IllegalArgumentException) {
                        when (action) {
                            "settings_save" -> response.put("block",services.settings.block(body.getString("block")))
                            "pause" -> response.put("block",services.settings.block("pause"))
                            "prompts_save" -> response.put("prompts",promptsView())
                        }
                    }
                }
                response
            }
        }.handle { value,failure ->
            if (failure == null) value else envelope(body).put("error",failureView(
                if (active.isCancelled) CancellationException("Management operation cancelled") else unwrap(failure),mutation))
        }
        result.whenComplete { _,_ -> links.forEach { it.close() } }
        return result
    }

    private fun validateRequest(body: JSONObject) {
        for (name in listOf("workspaceId","workspaceBinding","action")) require(body.opt(name) is String && body.getString(name).isNotBlank()) { "Missing $name" }
        val action = body.getString("action")
        val fields = when (action) {
            "read","models" -> emptySet()
            "settings_save" -> setOf("block","value","revision")
            "pause" -> setOf("paused")
            "prompts_read" -> setOf("revision","offset")
            "prompts_preview" -> setOf("config")
            "prompts_save" -> setOf("config","baseRevision")
            else -> throw IllegalArgumentException("Unknown management action")
        }
        require(body.keys().asSequence().all { it in fields + setOf("workspaceId","workspaceBinding","action") }) { "Unknown management field" }
        when (action) {
            "settings_save" -> {
                require(body.opt("block") is String && body.opt("value") is JSONObject) { "Settings save requires block and value" }
                integer(body,"revision")
            }
            "pause" -> require(body.opt("paused") is Boolean) { "Pause requires a Boolean" }
            "prompts_read" -> { optionalInteger(body,"revision"); optionalInteger(body,"offset") }
            "prompts_preview","prompts_save" -> {
                require(body.opt("config") is JSONObject) { "Prompt config must be an object" }
                if (action == "prompts_save") integer(body,"baseRevision")
            }
        }
    }
    private fun integer(body: JSONObject,name: String): Long {
        val value = body.opt(name)
        require(value is Number) { "$name must be an integer" }
        val number = value.toDouble()
        require(number.isFinite() && number >= 0 && number <= 9_007_199_254_740_991.0 && number == value.toLong().toDouble()) { "$name must be a nonnegative safe integer" }
        return value.toLong()
    }
    private fun optionalInteger(body: JSONObject,name: String) = if (body.has(name)) integer(body,name) else null
    private fun envelope(body: JSONObject) = JSONObject().put("workspaceId",body.optString("workspaceId"))
        .put("workspaceBinding",body.optString("workspaceBinding")).put("action",body.optString("action"))

    /** Same complete blocks as upstream settingsView. No hidden policy merge or second settings store. */
    private fun settingsView(): JSONObject {
        val settings = services.settings.current()
        val blocks = JSONObject()
        listOf("pause","policy","eval","executor").forEach { blocks.put(it,services.settings.block(it)) }
        val sources = runtime.sources.instances(settings).filter { it.installed && it.kind == "assistant" }.map { instance ->
            val kind = requireNotNull(runtime.sources.kind(instance.kind))
            JSONObject().put("id",instance.id).put("kind",instance.kind).put("title",localized(kind.title)).put("description",localized(kind.description))
                .put("installed",true).put("revision",runtime.store.blockRevision("source:" + instance.id))
                .put("value",services.settings.block("source:" + instance.id).getJSONObject("value"))
                .put("fields",JSONArray(kind.fields)).put("restarts",JSONArray(kind.setup?.accountFields.orEmpty()))
                .put("labels",runtime.store.get("source-labels:" + instance.id) ?: JSONObject()).put("facts",JSONObject())
                .put("capabilities",JSONObject().put("policyFields",false).put("rows",false).put("explicit",false).put("sync",kind.policySync != null))
        }
        return JSONObject().put("revision",runtime.store.get("settings-revision") ?: 0).put("policyVersion",policyVersion(settings))
            .put("blocks",blocks).put("sources",JSONArray(sources))
            .put("environment",JSONObject().put("root",settings.executor.directory.ifEmpty { File(runtime.config.stateDirectory,"work").path })
                .put("variables",environmentDeclarations()))
    }
    /** Upstream executor declarations; values are only included when the native host actually supplied them. */
    private fun environmentDeclarations(): JSONArray {
        val actual = host.environment(null).orEmpty().associateBy { it.key }
        val executor = listOf(
            Triple("DSH_SUPERAGENT_DIR","这个工单的执行目录","This ticket's execution directory"),
            Triple("DSH_SUPERAGENT_NAME","工单的短名","This ticket's short name"),
            Triple("DSH_SUPERAGENT_TICKET","工单标识","This ticket's identity"),
            Triple("DSH_SUPERAGENT_BLOCKED_COMMANDS","此执行环境禁止调用的命令","Commands blocked in this execution environment")
        ).map { (key,zh,en) -> JSONObject().put("key",key).put("description",localized(Localized(zh,en))).also {
            if (key != "DSH_SUPERAGENT_BLOCKED_COMMANDS") it.put("ticket",true)
            actual[key]?.let { value -> it.put("value",value.value) }
        } }
        val groups = JSONArray().put(JSONObject().put("owner","executor").put("enabled",true).put("variables",JSONArray(executor)))
        for ((owner,variables) in runtime.sources.declarations().filter { it.first == "assistant" }) {
            groups.put(JSONObject().put("owner",owner).put("enabled",runtime.sources.enabled(owner)).put("variables",JSONArray(variables.map {
                JSONObject().put("key",it.key).put("description",localized(it.description)).also { row -> actual[it.key]?.let { value -> row.put("value",value.value) } }
            })))
        }
        return groups
    }
    private fun promptsView(revision: Long? = null,offset: Long = 0): JSONObject {
        val latest = services.prompts.current()
        val selected = revision?.let(services.prompts::version) ?: latest
        val status = services.promptStatus()
        val sessions = status.sessions.mapNotNull { bound -> runtime.inbox.session(bound.sessionId)?.let {
            JSONObject().put("sessionId",bound.sessionId).put("revision",bound.revision).put("role",it.role.name).put("running",runtime.sessions.running(it.id))
        } }
        val parts = builtInParts().map { (key,part) ->
            JSONObject(part.toValue()).put("key",key).put("base",builtInBase(part.text)).put("placeholders",JSONArray(part.placeholders))
        }
        return JSONObject().put("current",latest.toJson()).put("selected",selected.toJson())
            .put("history",services.prompts.history(offset).toJson()).put("defaultChanged",JSONArray(services.prompts.defaultChanged(selected.config).map { it.toJson() }))
            .put("status",JSONObject().put("revision",status.revision).put("notificationPending",status.notificationPending).put("sessions",JSONArray(sessions)))
            .put("builtIn",JSONObject().put("sections",JSONArray(TEAM_PROMPT_SECTIONS)).put("defaults",defaultPrompts().toJson())
                .put("parts",JSONArray(parts)).put("skillName","^[a-z][a-z0-9-]*$").put("skillPrefix",SUPERAGENT_SKILL_PREFIX).put("builtin",JSONArray(listOf("github","feishu"))))
    }
    /** ResourceModelCatalog is already the native host's public DTO; preserve its declared metadata. */
    private fun catalogView(value: ResourceModelCatalog) = JSONObject().put("default",value.default?.let(::JSONObject) ?: JSONObject.NULL)
        .put("groups",JSONArray(value.groups.map { group ->
            JSONObject().put("id",group.id).put("name",group.name).put("models",JSONArray(group.models))
        })).put("failures",JSONArray(value.failures))
    private fun localized(value: Localized) = JSONObject().put("zh",value.zh).put("en",value.en)

    private fun failureView(failure: Throwable,mutation: Boolean): JSONObject {
        val error = unwrap(failure)
        val code = when (error) {
            is SettingsConflict,is PromptConflict -> "conflict"
            is SecurityException -> "forbidden"
            is CancellationException -> "cancelled"
            is UserError -> error.code
            is IllegalArgumentException -> "invalid_request"
            else -> "operation_failed"
        }
        val text = when (error) {
            is SettingsConflict,is PromptConflict -> error.message
            is SecurityException -> "Workspace management permission or binding changed."
            is CancellationException -> "The management operation was cancelled."
            is UserError -> if (error.code == "modelUnavailable") "The selected model is unavailable in this role's local configuration." else error.message
            is IllegalArgumentException -> "Invalid management request or configuration."
            else -> "The operation did not complete. Read current state before retrying."
        }
        return JSONObject().put("code",code).put("message",text)
            .put("operationMayHaveCommitted",mutation && error !is SettingsConflict && error !is PromptConflict && error !is UserError && error !is IllegalArgumentException)
            .also { if (error is UserError) it.put("values",JSONObject(error.values.filterKeys { key -> error.code != "modelUnavailable" || key != "error" })).put("missing",error.missing) }
    }
    private fun unwrap(error: Throwable): Throwable =
        if ((error is ExecutionException || error is CompletionException) && error.cause != null) unwrap(error.cause!!) else error
}
