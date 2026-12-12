package com.mindtravel.reduction.runtime.api.settings

import com.mindtravel.reduction.runtime.api.services.InstalledModelPackages
import org.json.JSONObject

/** One model resolution policy for settings previews, local dispatch and paired-model discovery. */
object ModelProfileResolver {
    data class Resolution(
        val plugin: String,
        val model: String,
        val known: Boolean,
        val localReady: Boolean,
        val pairedCandidate: Boolean,
        val canServePaired: Boolean,
        val route: String,
        val reason: String
    ) {
        fun toJson(): JSONObject = JSONObject().put("version", 1).put("plugin", plugin).put("model", model)
            .put("known", known).put("localReady", localReady).put("pairedCandidate", pairedCandidate)
            .put("canServePaired", canServePaired).put("route", route).put("reason", reason)
    }

    fun resolve(profile: RoleModelProfile, role: String = "", paired: JSONObject? = null): Resolution {
        require(role in setOf("", "assistant", "orchestrator", "worker")) { "未知模型角色" }
        val installed = ModelPlugins.profile(profile.plugin)
        val api = profile.apis[profile.plugin] ?: ModelApi()
        val model = installed?.model ?: api.model
        val reason = when {
            installed == null -> "not_installed"
            installed.model != null -> ""
            api.baseUrl.isBlank() -> "missing_base"
            runCatching { ModelApi.validateBase(api.baseUrl) }.isFailure -> "invalid_base"
            model.isBlank() -> "missing_model"
            api.key.isBlank() && (installed.provider.credential == ModelPlugins.Credential.REQUIRED ||
                java.net.URI(api.baseUrl).host.equals("api.openai.com", ignoreCase = true)) -> "missing_credential"
            else -> ""
        }
        val ready = reason.isEmpty()
        val canServe = installed?.provider?.adapter == "completions" && ready
        val candidate = !ready && role in setOf("assistant", "orchestrator") && model.isNotBlank() &&
            (installed?.provider?.adapter == "completions" ||
                (installed == null && InstalledModelPackages.idPattern.matches(profile.plugin)))
        val route = when {
            ready -> "local"
            !candidate || paired == null -> "none"
            !paired.has("roles") -> "check"
            else -> {
                val remote = paired.optJSONObject("roles")?.optJSONObject(role)
                if (remote?.optString("profile") == profile.plugin && remote.optString("model") == model) "desktop"
                else "none"
            }
        }
        return Resolution(profile.plugin, model, installed != null, ready, candidate, canServe, route, reason)
    }

    /** Partial form fields may be invalid while typing. Never persist or echo credentials. */
    fun preview(role: String, raw: String, paired: JSONObject? = null): String {
        val draft = JSONObject(raw)
        val plugin = draft.getString("plugin")
        val selected = draft.optJSONObject(plugin)
        val api = ModelApi(selected?.optString("baseUrl").orEmpty(), selected?.optString("model").orEmpty(),
            selected?.optString("key").orEmpty())
        return resolve(RoleModelProfile(plugin, mapOf(plugin to api)), role, paired).toJson().toString()
    }
}
