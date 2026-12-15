package com.mindtravel.reduction.plugin.model.support.codex

import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.api.model.ModelContent
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** Minimal catalog that removes Codex's model-defined built-in tools from one role session. */
internal object CodexModelCatalog {
    fun slug(model: String): String = if (model == "default") DesktopDefaults.codexModel else model

    fun write(model: String, capabilities: ModelCapabilities): File {
        val modalities = JSONArray().put("text")
        if (ModelContent.IMAGE in capabilities.inputs) modalities.put("image")
        val entry = JSONObject()
            .put("slug", slug(model))
            .put("display_name", slug(model))
            .put("description", "Reduction subscription session")
            .put("default_reasoning_level", JSONObject.NULL)
            .put("supported_reasoning_levels", JSONArray())
            .put("shell_type", "disabled")
            .put("visibility", "list")
            .put("supported_in_api", true)
            .put("priority", 1)
            .put("availability_nux", JSONObject.NULL)
            .put("upgrade", JSONObject.NULL)
            .put("model_messages", JSONObject().put("instructions_template", "Respond to the supplied messages."))
            .put("include_skills_usage_instructions", false)
            .put("include_plugin_usage_instructions", false)
            .put("include_apps_usage_instructions", false)
            .put("supports_reasoning_summary_parameter", true)
            .put("default_reasoning_summary", "auto")
            .put("support_verbosity", false)
            .put("default_verbosity", JSONObject.NULL)
            .put("apply_patch_tool_type", JSONObject.NULL)
            .put("web_search_tool_type", "text")
            .put("truncation_policy", JSONObject().put("mode", "tokens").put("limit", 10000))
            .put("supports_image_detail_original", false)
            .put("context_window", 272000)
            .put("max_context_window", 272000)
            .put("auto_compact_token_limit", JSONObject.NULL)
            .put("comp_hash", JSONObject.NULL)
            .put("effective_context_window_percent", 95)
            .put("experimental_supported_tools", JSONArray())
            .put("input_modalities", modalities)
            .put("supports_search_tool", false)
            .put("deferred_message_user_tools", false)
            .put("supports_experimental_context", false)
            .put("use_responses_lite", false)
            .put("supports_reasoning_effort_updates", false)
            .put("node_repl_auto_review_required", false)
            .put("node_repl_disabled", false)
            .put("tool_mode", "direct")
        val file = Files.createTempFile("reduction-codex-model-", ".json").toFile()
        file.writeText(JSONObject().put("models", JSONArray().put(entry)).toString())
        return file
    }
}
