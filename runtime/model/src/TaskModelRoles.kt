package com.mindtravel.reduction.runtime.model
import com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver
import org.json.JSONObject
object TaskModelRoles {
    private val identifier = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,119}(?:/[A-Za-z0-9_.-]{1,100})?")
    fun parse(raw: JSONObject?): JSONObject? {
        if (raw == null) return null
        val visible = JSONObject()
        for (name in listOf("assistant","worker")) {
            val role = raw.optJSONObject(name) ?: continue
            val provider = (role.opt("provider") as? String)?.takeIf(identifier::matches) ?: continue
            val model = (role.opt("model") as? String)?.takeIf(identifier::matches) ?: continue
            val view = JSONObject().put("provider",provider).put("model",model).put("configured",role.opt("configured")==true)
            (role.opt("revision") as? Number)?.let { view.put("revision",it) }
            role.optJSONObject("capabilities")?.let { view.put("capabilities",ModelCapabilities.publicView(it)) }
            visible.put(name,view)
        }
        return visible
    }
    fun preview(role: String, raw: String, paired: JSONObject? = null): String {
        val result = JSONObject(ModelProfileResolver.preview(role, raw, paired)); val draft = JSONObject(raw)
        val plugin = draft.getString("plugin")
        val remote = paired?.optJSONObject("roles")?.optJSONObject(role)?.optJSONObject("capabilities")
        val capabilities = remote?.let(ModelCapabilities::parse) ?: ModelCapabilities.resolve(plugin, result.optString("model"), draft.optJSONObject(plugin)?.optString("baseUrl").orEmpty())
        return result.put("capabilities", capabilities.toJson()).toString()
    }
}
