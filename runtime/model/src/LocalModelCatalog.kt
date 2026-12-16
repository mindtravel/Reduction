package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

data class DiscoveredModels(
    val login: String = "unknown", val models: Map<String, ModelCapabilities> = emptyMap(),
    val account: String = "", val version: String = "",
    val available: Boolean = login == "ready", val reason: String = ""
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
    fun profile(id: String?, model: String?): RoleModelProfile {
        val name = if (id == provider && model != null) model else access.defaultModel
        return RoleModelProfile(provider, mapOf(provider to ModelApi(model = name)))
    }
    fun open(model: String): ModelSession = access.open(model, capabilities(model)).let { session ->
        if (!access.keepsSessionAcrossTurns) session else object : ModelSession by session {
            override val reusableAcrossTurns = true
        }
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
                }
        })
    }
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
