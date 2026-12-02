package com.mindtravel.reduction.runtime.api.model

import org.json.JSONObject
import java.util.Locale

/** An immutable copy of backend-specific request options, scoped to exactly one provider. */
class ModelPluginOptions(val provider: String? = null, fields: JSONObject = JSONObject()) {
    private val json = fields.toString()

    init {
        require(provider != null || fields.length() == 0)
        require(provider == null || provider.matches(Regex("[a-z][a-z0-9-]*")))
        val protected = setOf("version", "provider", "model", "role", "messages", "input", "instructions", "tools",
            "tool_choice", "temperature", "stream", "metadata", "previous_response_id", "client_metadata", "api_key",
            "apikey", "authorization", "headers", "url", "base_url", "baseurl", "endpoint", "cancellation")
        fields.keys().forEach { key ->
            require(key.lowercase(Locale.ROOT) !in protected && !key.startsWith("dots_", ignoreCase = true)) {
                "插件扩展不能覆盖协议字段：$key"
            }
        }
    }

    fun fieldsFor(selected: String): JSONObject = if (selected == provider) JSONObject(json) else JSONObject()

    override fun equals(other: Any?): Boolean =
        other is ModelPluginOptions && provider == other.provider && fieldsEqual(JSONObject(json), JSONObject(other.json))

    override fun hashCode(): Int = provider.hashCode()

    private fun fieldsEqual(a: Any?, b: Any?): Boolean = when {
        a is JSONObject && b is JSONObject -> a.length() == b.length() && a.keys().asSequence().all {
            b.has(it) && fieldsEqual(a.get(it), b.get(it))
        }
        a is org.json.JSONArray && b is org.json.JSONArray ->
            a.length() == b.length() && (0 until a.length()).all { fieldsEqual(a.get(it), b.get(it)) }
        else -> a == b
    }
}
