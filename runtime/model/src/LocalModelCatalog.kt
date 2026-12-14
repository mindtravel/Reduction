package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** Workspace-scoped installation. It never receives a shared API key. */
interface LocalModelAccess {
    val provider: String
    val name: String
    val defaultModel: String
    val installed: Boolean
    val locked: Boolean
    val unavailable: String
    /** Changes when the installed program file or its version changes. Never an account value. */
    val programKey: String get() = ""
    fun discover(signal: CancelSignal): DiscoveredModels
    fun validate(model: String, effort: String?)
    fun open(model: String, capabilities: ModelCapabilities): ModelSession
}

data class DiscoveredModels(
    val login: String = "unknown",
    val models: Map<String, ModelCapabilities> = emptyMap(),
    val account: String = "",
    val version: String = ""
)

/** One cache per workspace keyed by account and program version. Reads never launch the local program. */
class LocalModelCatalog(private val access: LocalModelAccess) {
    private data class Snapshot(val key: String, val data: DiscoveredModels)
    @Volatile private var snapshot: Snapshot? = null
    @Volatile private var pending: CompletableFuture<DiscoveredModels>? = null
    private val lock = Any()
    val locked get() = access.locked
    val installed get() = access.installed
    val provider get() = access.provider
    val unavailable get() = access.unavailable
    val refreshing get() = pending?.isDone == false
    val cacheKey: String get() = usable()?.key.orEmpty()

    private fun key(data: DiscoveredModels) =
        listOf(access.programKey, data.account, data.version).joinToString("\u0000")

    private fun usable(): Snapshot? {
        val value = snapshot ?: return null
        return if (access.programKey.isEmpty() || value.key.startsWith(access.programKey + "\u0000")) value else null
    }

    fun selected(id: String?) = locked || id==provider
    fun validate(id:String,model:String,effort:String?) {
        require(id==provider) { "工作区已锁定本机模型" }
        access.validate(model,effort)
    }
    fun profile(id:String?,model:String?): RoleModelProfile {
        val name = if(id==provider && model!=null) model else access.defaultModel
        return RoleModelProfile(provider,mapOf(provider to ModelApi(model=name)))
    }
    fun open(model:String) = access.open(model, capabilities(model))
    fun capabilities(model:String): ModelCapabilities {
        if (!installed) return ModelCapabilities.unknown
        val data = usable()?.data ?: return ModelCapabilities.unknown
        val declared = data.models[model] ?: return ModelCapabilities.unknown
        return ModelCapabilities.resolve(provider, model, "", declared)
    }
    fun choices(): JSONArray {
        val data = usable()?.data ?: DiscoveredModels()
        if (!installed) return JSONArray()
        val names = if(data.models.isEmpty()) listOf(access.defaultModel) else
            data.models.keys.sortedBy { it!=access.defaultModel }
        return JSONArray(names.map { model ->
            JSONObject().put("name",access.name).put("provider",provider).put("model",model).put("installed",true)
                .put("login",data.login).put("capabilities",capabilities(model).toJson())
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
                    val result = runCatching { signal.ensureActive(); access.discover(signal) }
                        .getOrElse { previous?.data ?: DiscoveredModels() }
                    synchronized(lock) { snapshot = Snapshot(key(result), result) }
                    future.complete(result)
                } catch (failure: Throwable) {
                    future.completeExceptionally(failure)
                } finally {
                    synchronized(lock) { if (pending === future) pending = null }
                }
            }
        } catch (failure: Throwable) {
            synchronized(lock) { if (pending === future) pending = null }
            future.completeExceptionally(failure)
        }
        return future
    }
}
