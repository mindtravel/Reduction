package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

data class DiscoveredModels(
    val login: String = "unknown", val models: Map<String, ModelCapabilities> = emptyMap(),
    val account: String = "", val version: String = "",
    val available: Boolean = login == "ready", val reason: String = "",
    /** Optional display names by model id, for programs whose ids are not readable names. */
    val labels: Map<String, String> = emptyMap()
)
class LocalModelCatalog(private val access: SubscriptionModelPlugin) {
    private data class Snapshot(val key: String, val data: DiscoveredModels)
    @Volatile private var snapshot: Snapshot? = null
    @Volatile private var pending: CompletableFuture<DiscoveredModels>? = null
    private val lock = Any()
    val locked get() = access.locked
    val installed get() = access.installed
    val provider get() = access.provider
    val agent get() = access.agent
    val unavailable get() = access.unavailable
    val available get() = installed && usable()?.data?.available == true
    val keepsSessionAcrossTurns get() = access.keepsSessionAcrossTurns
    val runsWholeTask get() = access.runsWholeTask
    private fun key(data: DiscoveredModels) = listOf(access.programKey, data.account, data.version).joinToString("\u0000")
    private fun usable(): Snapshot? {
        val value = snapshot ?: return null
        return if (access.programKey.isEmpty() || value.key.startsWith(access.programKey + "\u0000")) value else null
    }
    fun unavailableReason(): String {
        if (!installed) return access.unavailable
        val data = usable()?.data ?: return ""
        return if (data.available) "" else data.reason
    }
    fun selected(id: String?) = locked || id == provider
    fun validate(id: String, model: String, effort: String?) {
        require(id == provider) { "工作区已锁定本机模型" }; access.validate(model, effort)
    }
    /** The selected model, and the reasoning effort chosen with it, kept in the profile so a change reopens the session. */
    fun profile(id: String?, model: String?, effort: String? = null): RoleModelProfile {
        val selected = id == provider && model != null
        val name = if (selected) model!! else access.defaultModel
        val options = if (selected && effort != null) ModelPluginOptions(provider, JSONObject().put(EFFORT, effort)) else ModelPluginOptions()
        return RoleModelProfile(provider, mapOf(provider to ModelApi(model = name, pluginOptions = options)))
    }
    /** The reasoning effort a [profile] of this program carries, if one was chosen. */
    fun effort(profile: RoleModelProfile): String? =
        if (profile.plugin != provider) null else profile.api()?.pluginOptions?.fieldsFor(provider)?.optString(EFFORT)?.ifBlank { null }
    fun open(model: String, directory: File? = null, effort: String? = null): ModelSession =
        wholeTask(access.open(model, capabilities(model), directory, effort))
    private fun wholeTask(session: ModelSession): ModelSession =
        if (!access.keepsSessionAcrossTurns && !access.runsWholeTask) session else object : ModelSession by session {
            override val reusableAcrossTurns = access.keepsSessionAcrossTurns || session.reusableAcrossTurns
            override val runsWholeTask = access.runsWholeTask || session.runsWholeTask
        }
    fun capabilities(model: String): ModelCapabilities {
        if (!installed) return ModelCapabilities.unknown
        val declared = usable()?.data?.models?.get(model) ?: return ModelCapabilities.unknown
        return ModelCapabilities.resolve(provider, model, "", declared)
    }
    fun choices(): JSONArray {
        val current = usable()
        val data = current?.data ?: DiscoveredModels()
        if (!installed) return JSONArray()
        val names = if (data.models.isEmpty()) listOf(access.defaultModel) else data.models.keys.sortedBy { it != access.defaultModel }
        return JSONArray(names.map { model ->
            JSONObject().put("name", access.name).put("provider", provider).put("model", model).put("installed", true)
                .put("login", data.login).put("capabilities", capabilities(model).toJson())
                .apply {
                    if (current != null) put("available", data.available).put("reason", data.reason)
                    data.labels[model]?.let { put("label", it) }
                    // Whole-task programs cannot call host tools, so they are offered to the worker only.
                    if (access.runsWholeTask) put("roles", JSONArray().put("worker"))
                }
        })
    }
    private companion object { const val EFFORT = "reasoning_effort" }
    /** Waitable refresh: concurrent callers share one bounded discovery, with no time-based expiry. */
    fun refresh(executor: Executor, signal: CancelSignal): CompletableFuture<DiscoveredModels> {
        if (!installed) return CompletableFuture.completedFuture(DiscoveredModels())
        val future = synchronized(lock) {
            pending?.takeIf { !it.isDone }?.let { return it }
            CompletableFuture<DiscoveredModels>().also { pending = it }
        }
        try {
            executor.execute {
                try {
                    val previous = usable()
                    val result = runCatching { signal.ensureActive(); access.discover(signal) }.getOrElse { previous?.data ?: DiscoveredModels() }
                    synchronized(lock) { snapshot = Snapshot(key(result), result) }; future.complete(result)
                } catch (failure: Throwable) { future.completeExceptionally(failure) }
                finally { synchronized(lock) { if (pending === future) pending = null } }
            }
        } catch (failure: Throwable) {
            synchronized(lock) { if (pending === future) pending = null }; future.completeExceptionally(failure)
        }
        return future
    }
}

/** Every installed subscription program of one workspace; a role selection names one by provider id. */
class LocalModelCatalogs(val catalogs: List<LocalModelCatalog>) {
    constructor(single: LocalModelCatalog) : this(listOf(single))
    /** A workspace pinned to one program by its environment uses only that program. */
    val locked: LocalModelCatalog? get() = catalogs.firstOrNull { it.locked }
    fun of(provider: String?): LocalModelCatalog? = catalogs.firstOrNull { provider != null && it.provider == provider }
    fun selected(id: String?): LocalModelCatalog? = locked ?: of(id)
    fun forAgent(agent: String?): LocalModelCatalog? = catalogs.firstOrNull { agent != null && it.agent == agent }
    fun choices(): JSONArray = JSONArray().also { all ->
        for (catalog in catalogs) catalog.choices().let { for (i in 0 until it.length()) all.put(it.get(i)) }
    }
    fun refresh(executor: Executor, signal: CancelSignal): CompletableFuture<Unit> =
        CompletableFuture.allOf(*catalogs.map { it.refresh(executor, signal) }.toTypedArray()).thenApply { }
}
