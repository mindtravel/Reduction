package com.mindtravel.reduction.runtime.model

import org.json.JSONObject

/** One wire definition for the desktop task models shown on a paired phone. */
object TaskModelRoles {
    private val identifier = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,119}(?:/[A-Za-z0-9_.-]{1,100})?")
    private val roles = listOf("assistant","worker")

    /** Filter, validate and redact role information. Unknown fields never cross the wire. */
    fun parse(raw: JSONObject?): JSONObject? {
        if (raw == null) return null
        val visible = JSONObject()
        for (name in roles) {
            val role = raw.optJSONObject(name) ?: continue
            val provider = (role.opt("provider") as? String)?.takeIf(identifier::matches) ?: continue
            val model = (role.opt("model") as? String)?.takeIf(identifier::matches) ?: continue
            val view = JSONObject().put("provider",provider).put("model",model)
                .put("configured",role.opt("configured")==true)
            (role.opt("revision") as? Number)?.let { view.put("revision",it) }
            role.optJSONObject("capabilities")?.let { view.put("capabilities",ModelCapabilities.publicView(it)) }
            visible.put(name,view)
        }
        return visible
    }
}
