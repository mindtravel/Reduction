package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Workspace-scoped installation. It never receives a shared API key. */
interface LocalModelAccess {
    val provider: String
    val name: String
    val defaultModel: String
    val installed: Boolean
    val locked: Boolean
    val unavailable: String
    fun discover(signal: CancelSignal): DiscoveredModels
    fun validate(model: String, effort: String?)
    fun open(model: String): ModelSession
}

data class DiscoveredModels(val login: String = "unknown", val models: Map<String,ModelCapabilities> = emptyMap())

/** One cache per workspace. Reads for UI and paired status never launch the local program. */
class LocalModelCatalog(private val access: LocalModelAccess, private val clock: () -> Long = System::nanoTime) {
    @Volatile private var snapshot = DiscoveredModels()
    @Volatile var refreshing = false
        private set
    private var lastRead: Long? = null
    val locked get() = access.locked
    val installed get() = access.installed
    val provider get() = access.provider
    val unavailable get() = access.unavailable
    fun selected(id: String?) = locked || id==provider
    fun validate(id:String,model:String,effort:String?) {
        require(id==provider) { "工作区已锁定本机模型" }
        access.validate(model,effort)
    }
    fun profile(id:String?,model:String?): RoleModelProfile {
        val name = if(id==provider && model!=null) model else access.defaultModel
        return RoleModelProfile(provider,mapOf(provider to ModelApi(model=name)))
    }
    fun open(model:String) = access.open(model)
    fun capabilities(model:String) = if (installed) snapshot.models[model] ?: ModelCapabilities.unknown else ModelCapabilities.unknown
    fun choices(): JSONArray {
        val data = snapshot
        if (!installed) return JSONArray()
        val names = if(data.models.isEmpty()) listOf(access.defaultModel) else
            data.models.keys.sortedBy { it!=access.defaultModel }
        return JSONArray(names.map { model ->
            JSONObject().put("name",access.name).put("provider",provider).put("model",model).put("installed",true)
                .put("login",data.login).put("capabilities",(data.models[model] ?: ModelCapabilities.unknown).toJson())
        })
    }

    @Synchronized fun refresh(executor: Executor, signal: CancelSignal) {
        if (refreshing || !installed || lastRead?.let { clock()-it < TimeUnit.SECONDS.toNanos(15) }==true) return
        refreshing=true
        try {
            executor.execute {
                try {
                    val result=runCatching { signal.ensureActive(); access.discover(signal) }.getOrDefault(DiscoveredModels())
                    synchronized(this) {
                        snapshot=result
                        lastRead=clock()
                    }
                } finally { refreshing=false }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { refreshing=false }
    }
}
