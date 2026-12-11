package com.mindtravel.reduction.runtime.api.settings

import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import org.json.JSONObject
import java.net.URI

data class ModelApi(val baseUrl: String = "", val model: String = "", val key: String = "",
                    val pluginOptions: ModelPluginOptions = ModelPluginOptions()) {
    fun toJson() = JSONObject().put("baseUrl", baseUrl).put("model", model).put("key", key).apply {
        pluginOptions.provider?.let { put("pluginOptions", pluginOptions.fieldsFor(it)) }
    }
    override fun toString() = "ModelApi(model=$model)"

    companion object {
        fun read(json: JSONObject, provider: String): ModelApi {
            require(json.keys().asSequence().all { it in setOf("baseUrl", "model", "key", "pluginOptions") })
            val options = if (json.has("pluginOptions")) ModelPluginOptions(provider, json.getJSONObject("pluginOptions")) else ModelPluginOptions()
            return ModelApi(json.modelText("baseUrl"), json.modelText("model"), json.modelText("key"), options)
                .also { validateBase(it.baseUrl) }
        }
        fun validateBase(base: String) {
            if (base.isBlank()) return
            val uri = URI(base)
            require(uri.host != null && uri.scheme in setOf("http", "https") &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) { "请输入有效的 API 基础地址" }
        }
    }
}

data class RoleModelProfile(val plugin: String, val apis: Map<String, ModelApi>) {
    init {
        require(validId(plugin)) { "模型插件标识无效" }
        for ((id, api) in apis) {
            require(validId(id)) { "模型配置标识无效" }
            val provider = ModelPlugins.profile(id)?.provider?.id
            require(provider == null || api.pluginOptions.provider == null || api.pluginOptions.provider == provider) { "模型配置与插件扩展不匹配：$id" }
        }
    }

    fun api(): ModelApi? = when {
        plugin in apis -> apis[plugin]
        plugin in ModelPlugins.configurable -> ModelApi()
        else -> null
    }

    fun model(): String = api()?.model ?: ModelPlugins.profile(plugin)?.model.orEmpty()

    fun missingApi(): Boolean = !ModelProfileResolver.resolve(this).localReady

    fun toJson() = JSONObject().put("plugin", plugin).apply {
        for (id in apis.keys + ModelPlugins.configurable) put(id, (apis[id] ?: ModelApi()).toJson())
    }

    companion object {
        private val identifier = Regex("[a-z][a-z0-9-]{0,95}")
        private fun validId(id: String) = identifier.matches(id) && id !in setOf("plugin","constructor","prototype")

        fun read(json: JSONObject): RoleModelProfile {
            // Keep local credentials for an uninstalled provider. Only registered profiles can route a request.
            val saved = json.keys().asSequence().filter { it != "plugin" }.toSet()
            val apis = (saved + ModelPlugins.configurable).associateWith { id ->
                if (id in saved) ModelApi.read(json.getJSONObject(id), ModelPlugins.profile(id)?.provider?.id ?: id)
                else ModelApi()
            }
            return RoleModelProfile(json.modelText("plugin"), apis)
        }
    }
}

data class RoleModels(val assistant: RoleModelProfile, val orchestrator: RoleModelProfile, val worker: RoleModelProfile) {
    fun toJson() = JSONObject().put("assistant", assistant.toJson()).put("orchestrator", orchestrator.toJson())
        .put("worker", worker.toJson())

    companion object {
        fun read(json: JSONObject): RoleModels {
            require(json.keys().asSequence().toSet() == setOf("assistant", "orchestrator", "worker"))
            return RoleModels(RoleModelProfile.read(json.getJSONObject("assistant")),
                RoleModelProfile.read(json.getJSONObject("orchestrator")),
                RoleModelProfile.read(json.getJSONObject("worker")))
        }
    }
}

private fun JSONObject.modelText(key: String): String =
    get(key) as? String ?: throw IllegalArgumentException("字段 " + key + " 需要字符串")
