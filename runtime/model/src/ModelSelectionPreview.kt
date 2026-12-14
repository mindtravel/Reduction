package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver
import org.json.JSONObject

/** Settings previews share the same model resolution and capability projection as sending. */
object ModelSelectionPreview {
    fun preview(role: String, raw: String, paired: JSONObject? = null): String {
        val result = JSONObject(ModelProfileResolver.preview(role, raw, paired))
        val draft = JSONObject(raw)
        val plugin = draft.getString("plugin")
        val base = draft.optJSONObject(plugin)?.optString("baseUrl").orEmpty()
        val model = result.optString("model")
        val remote = paired?.optJSONObject("roles")?.optJSONObject(role)?.optJSONObject("capabilities")
        val capabilities = remote?.let { ModelCapabilities.parse(it) }
            ?: ModelCapabilities.resolve(plugin, model, base)
        return result.put("capabilities", capabilities.toJson()).toString()
    }
}
