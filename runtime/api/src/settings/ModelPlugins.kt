package com.mindtravel.reduction.runtime.api.settings

import org.json.JSONObject

/** The shipped provider presets: one data row each, no install or per-provider code. */
object ModelPlugins {
    enum class Credential { REQUIRED, OPENAI_HOST, HOST }

    data class Provider(
        val id: String,
        val adapter: String,
        val credential: Credential,
        val defaultBaseUrl: String = "",
        val defaultModel: String = "",
        val inputs: List<String> = emptyList(),
        val environmentCredential: String = "",
        val officialBaseUrls: List<String> = emptyList(),
        /**
         * A request header this provider needs on every call, valued with one id per model
         * session. A subscription gateway uses it to keep a conversation on one route.
         */
        val sessionHeader: String = "",
        /** Reasoning-effort values this provider accepts for the `reasoning_effort` option. */
        val reasoningEfforts: List<String> = emptyList(),
        /** Whether this provider accepts the `thinking` completion option. */
        val thinking: Boolean = false,
        /** Whether this provider returns its reasoning text, which must be replayed on continuation. */
        val reasoningContent: Boolean = false,
        /** Whether the provider prices a prompt cache, so a growing context can be cheaper than a reboot. */
        val promptCache: Boolean = false,
        /** The provider as the person knows it; empty falls back to the address's host. */
        val name: String = "",
        /** Where this provider tells an account its balance, when it does. */
        val balance: BalanceQuery? = null,
    )

    /**
     * A balance read declared as data: one GET to [url] with the role's own key, and the answer's
     * field names. [list] names an array of balances, or is empty when the answer is one balance.
     * [available] names a boolean that is false when the account can no longer pay for requests.
     */
    data class BalanceQuery(val url: String, val amount: String, val currency: String = "",
                            val list: String = "", val available: String = "")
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
            val officialBaseUrls = entry.optJSONArray("officialBaseUrls")?.let { array ->
                (0 until array.length()).map { array.getString(it).trimEnd('/') }
            }.orEmpty()
            val provider = Provider(
                id = id,
                adapter = entry.getString("adapter"),
                credential = credential,
                defaultBaseUrl = entry.optString("defaultBaseUrl").trimEnd('/'),
                defaultModel = entry.optString("defaultModel"),
                inputs = entry.optJSONArray("inputs")?.let { kinds ->
                    (0 until kinds.length()).map { kinds.getString(it) }
                }.orEmpty(),
                environmentCredential = entry.optString("environmentCredential"),
                officialBaseUrls = officialBaseUrls,
                sessionHeader = entry.optString("sessionHeader").also { name ->
                    require(name.isEmpty() || Regex("[A-Za-z][A-Za-z0-9-]{0,63}").matches(name) &&
                        !name.equals("Authorization", ignoreCase = true)) { "模型插件的会话请求头无效：$id" }
                },
                reasoningEfforts = entry.optJSONArray("reasoningEfforts")?.let { efforts ->
                    (0 until efforts.length()).map { efforts.getString(it) }
                }.orEmpty(),
                thinking = entry.optBoolean("thinking", false),
                reasoningContent = entry.optBoolean("reasoningContent", false),
                promptCache = entry.optBoolean("promptCache", false),
                name = entry.optString("name"),
                balance = entry.optJSONObject("balance")?.let { query ->
                    BalanceQuery(query.getString("url"), query.getString("amount"), query.optString("currency"),
                        query.optString("list"), query.optString("available")).also {
                        // The key travels with this read, so it may only go to the provider's own https address.
                        val uri = java.net.URI(it.url)
                        require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
                            officialBaseUrls.any { base -> java.net.URI(base).host == uri.host }) { "模型插件的余额地址无效：$id" }
                    }
                },
            )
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

    val providers: List<Provider> get() = catalog.providers
    val configurable: Set<String> get() = catalog.profiles.values.filter { it.model == null }.map { it.id }.toSet()
    fun provider(id: String): Provider? = catalog.providers.singleOrNull { it.id == id }
    /** A provider's declared default address; callers name the provider instead of relying on a hidden default. */
    fun defaultBase(id: String): String =
        checkNotNull(provider(id)?.defaultBaseUrl?.takeIf(String::isNotBlank)) { "模型插件目录缺少 $id 默认地址" }
    fun profile(id: String): Profile? = catalog.profiles[id]

    /**
     * Any id the catalogue does not name is a custom endpoint: the role's saved address, key and
     * model are enough, and its saved [endpoint] picks the adapter and session header a catalogue
     * row would declare. Keys are optional unless the endpoint is OpenAI's own.
     */
    fun custom(id: String, endpoint: ModelEndpoint = ModelEndpoint()): Provider? =
        if (id.isNotBlank() && profile(id) == null && provider(id) == null)
            Provider(id, adapter = endpoint.protocol, credential = Credential.OPENAI_HOST,
                sessionHeader = endpoint.sessionHeader) else null

    fun hostedModels(provider: String): Map<String, String> = catalog.profiles.values
        .filter { it.provider.id == provider && it.model != null }
        .associate { it.id to checkNotNull(it.model) }
}
