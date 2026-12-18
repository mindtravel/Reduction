package com.mindtravel.reduction.runtime.api.settings

import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * How a custom entry reaches its endpoint: the wire protocol (an installed adapter id), fixed
 * request headers, and a header valued with one id per model session. Catalogue providers declare
 * these in their preset row instead, so only a custom entry may leave the defaults.
 */
data class ModelEndpoint(val protocol: String = DEFAULT_PROTOCOL, val headers: Map<String, String> = emptyMap(),
                         val sessionHeader: String = "") {
    init {
        require(protocolName.matches(protocol)) { "模型接口协议无效" }
        require(headers.size <= MAX_HEADERS) { "自定义请求头过多" }
        for ((name, value) in headers) {
            require(validHeaderName(name)) { "自定义请求头名称无效或由程序管理：$name" }
            require(headerValue.matches(value)) { "自定义请求头的值无效：$name" }
        }
        require(headers.keys.map { it.lowercase(Locale.ROOT) }.distinct().size == headers.size) { "自定义请求头重复" }
        require(sessionHeader.isEmpty() || validHeaderName(sessionHeader) &&
            headers.keys.none { it.equals(sessionHeader, ignoreCase = true) }) { "会话请求头名称无效或与自定义请求头重复" }
    }

    val isDefault: Boolean get() = protocol == DEFAULT_PROTOCOL && headers.isEmpty() && sessionHeader.isEmpty()

    // A header value may be a credential, so it is never rendered.
    override fun toString() = "ModelEndpoint(protocol=$protocol)"

    companion object {
        const val DEFAULT_PROTOCOL = "completions"
        const val MAX_HEADERS = 16
        internal val KEYS = setOf("protocol", "headers", "sessionHeader")
        private val protocolName = Regex("[a-z][a-z0-9-]{0,31}")
        private val headerName = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")
        private val headerValue = Regex("[\\x20-\\x7E]{1,2048}")
        // The transport owns credentials, framing and connection handling.
        private val reserved = setOf("authorization", "proxy-authorization", "host", "content-length", "content-type",
            "transfer-encoding", "connection", "keep-alive", "upgrade", "te", "trailer", "accept-encoding", "expect", "cookie")

        fun validHeaderName(name: String) = headerName.matches(name) && name.lowercase(Locale.ROOT) !in reserved

        internal fun read(json: JSONObject): ModelEndpoint {
            val headers = if (json.has("headers")) json.getJSONObject("headers").let { raw ->
                raw.keys().asSequence().toList().associateWith { name ->
                    raw.get(name) as? String ?: throw IllegalArgumentException("自定义请求头的值需要字符串：$name")
                }
            } else emptyMap()
            return ModelEndpoint(if (json.has("protocol")) json.modelText("protocol") else DEFAULT_PROTOCOL, headers,
                if (json.has("sessionHeader")) json.modelText("sessionHeader") else "")
        }
    }
}

data class ModelApi(val baseUrl: String = "", val model: String = "", val key: String = "",
                    val pluginOptions: ModelPluginOptions = ModelPluginOptions(),
                    val endpoint: ModelEndpoint = ModelEndpoint(),
                    val unknown: UnknownFields = UnknownFields.NONE) {
    // A default endpoint field is left out, so an entry that uses none stays readable by a release
    // that predates these fields.
    fun toJson() = JSONObject().put("baseUrl", baseUrl).put("model", model).put("key", key).apply {
        pluginOptions.provider?.let { put("pluginOptions", pluginOptions.fieldsFor(it)) }
        if (endpoint.protocol != ModelEndpoint.DEFAULT_PROTOCOL) put("protocol", endpoint.protocol)
        if (endpoint.headers.isNotEmpty()) put("headers", JSONObject().apply { endpoint.headers.forEach { (name, value) -> put(name, value) } })
        if (endpoint.sessionHeader.isNotEmpty()) put("sessionHeader", endpoint.sessionHeader)
        unknown.writeTo(this)
    }
    override fun toString() = "ModelApi(model=$model)"

    companion object {
        private val KEYS = setOf("baseUrl", "model", "key", "pluginOptions") + ModelEndpoint.KEYS

        fun read(json: JSONObject, provider: String): ModelApi {
            // A field from a newer release is kept, not refused: refusing it made the whole configuration unreadable.
            val options = if (json.has("pluginOptions")) ModelPluginOptions(provider, json.getJSONObject("pluginOptions")) else ModelPluginOptions()
            return ModelApi(json.modelText("baseUrl"), json.modelText("model"), json.modelText("key"), options, ModelEndpoint.read(json),
                UnknownFields.of(json) { it in KEYS }).also { validateBase(it.baseUrl) }
        }
        fun validateBase(base: String) {
            if (base.isBlank()) return
            val uri = URI(base)
            require(uri.host != null && uri.scheme in setOf("http", "https") &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) { "请输入有效的 API 基础地址" }
        }
    }
}

data class RoleModelProfile(val plugin: String, val apis: Map<String, ModelApi>,
                            val unknown: UnknownFields = UnknownFields.NONE) {
    init {
        require(validId(plugin)) { "模型插件标识无效" }
        for ((id, api) in apis) {
            require(validId(id)) { "模型配置标识无效" }
            val provider = ModelPlugins.profile(id)?.provider?.id
            require(provider == null || api.pluginOptions.provider == null || api.pluginOptions.provider == provider) { "模型配置与插件扩展不匹配：$id" }
            require(api.endpoint.isDefault || ModelPlugins.custom(id) != null) { "只有自定义接口可以设置协议和请求头：$id" }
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
        unknown.writeTo(this)
    }

    companion object {
        private val identifier = Regex("[a-z][a-z0-9-]{0,95}")
        private fun validId(id: String) = identifier.matches(id) && id !in setOf("plugin","constructor","prototype")

        fun read(json: JSONObject): RoleModelProfile {
            // Keep local credentials for an uninstalled provider. Only registered profiles can route a request.
            // An entry is an object under a profile ID with an entry field; anything else came from a newer release and is kept.
            fun entry(key: String) = key != "plugin" && validId(key) &&
                (json.opt(key) as? JSONObject)?.let { value -> listOf("baseUrl", "model", "key").any(value::has) } == true
            val saved = json.keys().asSequence().filter(::entry).toSet()
            val apis = (saved + ModelPlugins.configurable).associateWith { id ->
                if (id in saved) ModelApi.read(json.getJSONObject(id), ModelPlugins.profile(id)?.provider?.id ?: id)
                else ModelApi()
            }
            return RoleModelProfile(json.modelText("plugin"), apis, UnknownFields.of(json) { it == "plugin" || entry(it) })
        }
    }
}

data class RoleModels(val assistant: RoleModelProfile, val orchestrator: RoleModelProfile, val worker: RoleModelProfile,
                      val unknown: UnknownFields = UnknownFields.NONE) {
    fun toJson() = JSONObject().put("assistant", assistant.toJson()).put("orchestrator", orchestrator.toJson())
        .put("worker", worker.toJson()).also { unknown.writeTo(it) }

    companion object {
        fun read(json: JSONObject): RoleModels {
            val roles = setOf("assistant", "orchestrator", "worker")
            require(json.keys().asSequence().toSet().containsAll(roles))
            return RoleModels(RoleModelProfile.read(json.getJSONObject("assistant")),
                RoleModelProfile.read(json.getJSONObject("orchestrator")),
                RoleModelProfile.read(json.getJSONObject("worker")), UnknownFields.of(json) { it in roles })
        }
    }
}

private fun JSONObject.modelText(key: String): String =
    get(key) as? String ?: throw IllegalArgumentException("字段 " + key + " 需要字符串")
