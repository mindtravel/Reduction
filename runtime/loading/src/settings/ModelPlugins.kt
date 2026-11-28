package com.mindtravel.reduction.core.settings

import com.mindtravel.reduction.model.chat.ModelPluginOptions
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
            return ModelApi(json.requiredText("baseUrl"), json.requiredText("model"), json.requiredText("key"), options)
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

object ModelPlugins {
    enum class Credential { REQUIRED, OPENAI_HOST, HOST }

    data class Provider(val id: String, val adapter: String, val credential: Credential)
    data class Profile(val id: String, val provider: Provider, val model: String?)

    private data class Catalog(val providers: List<Provider>, val profiles: Map<String, Profile>)
    private val catalog: Catalog by lazy {
        val source = requireNotNull(javaClass.getResourceAsStream("/release/model-plugins.json")) {
            "安装包缺少模型插件目录"
        }
        val manifest = source.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        require(manifest.getInt("version") == 1) { "不支持的模型插件目录版本" }
        val providers = linkedMapOf<String, Provider>()
        val profiles = linkedMapOf<String, Profile>()
        val declared = manifest.getJSONArray("providers")
        for (index in 0 until declared.length()) {
            val entry = declared.getJSONObject(index)
            val id = entry.getString("id")
            val credential = when (entry.getString("credential")) {
                "required" -> Credential.REQUIRED
                "openai-host" -> Credential.OPENAI_HOST
                "host" -> Credential.HOST
                else -> error("未知的模型凭据类型")
            }
            val provider = Provider(id, entry.getString("adapter"), credential)
            check(providers.put(id, provider) == null) { "模型插件 ID 重复：$id" }
            val selections = entry.getJSONArray("profiles")
            check(selections.length() > 0) { "模型插件没有可选项：$id" }
            for (choice in 0 until selections.length()) {
                val row = selections.getJSONObject(choice)
                val profileId = row.getString("id")
                val model = row.optString("model").takeIf(String::isNotBlank)
                check((model != null) == (credential == Credential.HOST)) { "模型插件配置无效：$profileId" }
                check(profiles.put(profileId, Profile(profileId, provider, model)) == null) {
                    "模型选项 ID 重复：$profileId"
                }
            }
        }
        Catalog(providers.values.toList(), profiles.toMap())
    }

    @Volatile private var packages: CapabilityPackages? = null
    @Synchronized fun usePackages(store: CapabilityPackages?): CapabilityPackages? {
        val previous = packages
        packages = store
        return previous
    }
    fun checkBinding(id: String): () -> Unit {
        if (!CapabilityPackages.idPattern.matches(id)) return {}
        val store = checkNotNull(packages) { "此设备未安装模型提供方" }
        val binding = store.installed().singleOrNull { it.id == id && it.kind == "model" && it.enabled }
            ?: error("此设备未启用所选模型提供方")
        return { check(store.isCurrent(binding)) { "模型提供方已停用或更换" } }
    }
    private fun additions() = packages?.installed().orEmpty().filter { it.enabled && it.kind == "model" }
        .associate { it.id to Profile(it.id, Provider(it.id, it.provider.getString("adapter"), Credential.OPENAI_HOST), null) }
    val providers: List<Provider> get() = catalog.providers + additions().values.map { it.provider }
    val configurable: Set<String> get() = catalog.profiles.values.filter { it.model == null }.map { it.id }.toSet() + additions().keys
    fun profile(id: String): Profile? = catalog.profiles[id] ?: additions()[id]
    fun observedPackageEpoch(id: String): String? = if (!CapabilityPackages.idPattern.matches(id)) null else
        runCatching { packages?.installed()?.singleOrNull { it.id==id && it.kind=="model" }?.epoch }.getOrNull()
    fun hostedModels(provider: String): Map<String, String> = catalog.profiles.values
        .filter { it.provider.id == provider && it.model != null }
        .associate { it.id to checkNotNull(it.model) }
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

    fun api(): ModelApi? = if (plugin in ModelPlugins.configurable) apis[plugin] ?: ModelApi() else null

    fun model(): String = api()?.model ?: ModelPlugins.profile(plugin)?.model.orEmpty()

    fun missingApi(): Boolean = ModelPlugins.profile(plugin) == null || api()?.let {
        it.baseUrl.isBlank() || it.model.isBlank() || (it.key.isBlank() &&
            (ModelPlugins.profile(plugin)?.provider?.credential == ModelPlugins.Credential.REQUIRED ||
                URI(it.baseUrl).host.equals("api.openai.com", ignoreCase = true)))
    } == true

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
            return RoleModelProfile(json.requiredText("plugin"), apis)
        }
    }
}

data class RoleModels(val assistant: RoleModelProfile, val chief: RoleModelProfile, val staff: RoleModelProfile) {
    fun toJson() = JSONObject().put("assistant", assistant.toJson()).put("chief", chief.toJson())
        .put("staff", staff.toJson())

    companion object {
        fun read(json: JSONObject): RoleModels {
            require(json.keys().asSequence().toSet() == setOf("assistant", "chief", "staff"))
            return RoleModels(RoleModelProfile.read(json.getJSONObject("assistant")),
                RoleModelProfile.read(json.getJSONObject("chief")),
                RoleModelProfile.read(json.getJSONObject("staff")))
        }
    }
}
