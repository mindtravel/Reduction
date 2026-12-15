package com.mindtravel.reduction.plugin.model.support.codex

import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import org.json.JSONArray
import org.json.JSONObject

data class CodexFeatureState(val stage: String, val enabled: Boolean)

/**
 * Builds one thread's isolation config from the keys the running Codex version actually reports.
 * Capabilities are semantic requirements, not a fixed version feature list.
 */
internal object CodexIsolation {
    private data class Capability(
        val label: String,
        val requiredConfigKey: String? = null,
        val features: List<String> = emptyList(),
        val modelCatalog: Boolean = false,
    )

    private val capabilities = listOf(
        Capability("内置命令行", features = listOf(
            "shell_tool", "unified_exec_tty", "shell_snapshot", "shell_snapshot_v2"), modelCatalog = true),
        Capability("内置查看与等待工具", features = listOf(
            "view_image", "sleep_tool", "defer_current_time_tool", "utc_environment_date")),
        Capability("补丁工具", features = listOf(
            "apply_patch_freeform", "apply_patch_streaming_events", "apply_patch_preserve_line_endings"),
            modelCatalog = true),
        Capability("联网搜索", requiredConfigKey = "web_search", features = listOf(
            "web_search_request", "web_search_cached", "web_search_indexed_default",
            "standalone_web_search", "search_tool", "tool_search", "prefer_search_mcp"), modelCatalog = true),
        Capability("项目说明与环境提示", requiredConfigKey = "project_doc_max_bytes", features = listOf(
            "defer_environment_context", "per_environment_context", "stable_environment_tools",
            "deferred_executor")),
        Capability("记忆", requiredConfigKey = "memories", features = listOf(
            "memories", "memory_tool", "chronicle", "external_agent_memory_import")),
        Capability("插件与应用", requiredConfigKey = "plugins", features = listOf(
            "plugins", "remote_plugin", "plugin_hooks", "plugin_sharing", "recommended_plugins",
            "plugin_discovery_prefetch", "apps", "enable_mcp_apps", "catalog_apps_instructions",
            "apps_early_resource_discovery")),
        Capability("MCP 服务器", requiredConfigKey = "mcp_servers", features = listOf(
            "mcp_2026_07_28", "codex_apps_mcp_2026_07_28", "mcp_connection_sharing",
            "mcp_shared_repl_cwd", "mcp_lazy_stdio_startup")),
        Capability("技能", requiredConfigKey = "skills", features = listOf(
            "skill_mcp_dependency_install", "omit_skill_descriptions", "skill_search",
            "skill_catalog_deltas", "compress_skill_paths", "skip_host_skill_discovery",
            "pathless_host_skills")),
        Capability("计划与提问工具", requiredConfigKey = "tools", features = listOf(
            "request_permissions_tool", "default_mode_request_user_input", "exec_permission_approvals",
            "write_stdin_approval", "token_budget", "current_time_reminder",
            "send_message_to_user_async", "send_async_message", "defer_async_user_messaging",
            "agent_message_board", "agent_message_board_mcp")),
        Capability("浏览器与电脑操作", features = listOf(
            "browser_use", "browser_use_external", "browser_use_full_cdp_access",
            "computer_use", "in_app_browser", "browser_annotation_api")),
        Capability("图片生成", features = listOf("image_generation", "defer_image_generation")),
        Capability("自动化脚本与代码模式", features = listOf(
            "js_repl", "js_repl_tools_only", "code_mode", "code_mode_only", "config_tools",
            "remote_control", "hooks", "multi_agent", "multi_agent_v2", "multi_agent_v2_dynamic_tools",
            "multi_agent_mode", "goals", "tool_suggest")),
    )

    private fun failure(message: String) =
        ModelFailure(ModelFailureKind.PROVIDER_FAILURE, message)

    private fun settings(): Map<String, Any> = linkedMapOf(
        "model_provider" to "openai",
        "web_search" to "disabled",
        "notify" to JSONArray(),
        "instructions" to "",
        "developer_instructions" to "",
        "project_doc_max_bytes" to 0,
        "project_doc_fallback_filenames" to JSONArray(),
        "include_permissions_instructions" to false,
        "include_apps_instructions" to false,
        "include_collaboration_mode_instructions" to false,
        "include_environment_context" to false,
        "include_environment_context_time" to false,
        "experimental_use_unified_exec_tool" to false,
        "allow_login_shell" to false,
        "skills" to JSONObject().put("include_instructions", false),
        "memories" to JSONObject().put("generate_memories", false).put("use_memories", false),
        "tools" to JSONObject()
            .put("update_plan", JSONObject().put("enabled", false))
            .put("experimental_request_user_input", JSONObject().put("enabled", false)),
    )

    private fun requireKey(keys: Set<String>, key: String, label: String) {
        if (key !in keys) throw failure("无法确认 Codex 已隔离「$label」：当前版本没有配置键 $key")
    }

    private fun disableEntries(config: JSONObject, group: String): JSONObject? {
        val entries = config.optJSONObject(group) ?: return null
        val disabled = JSONObject()
        for (name in entries.keys()) {
            val entry = entries.optJSONObject(name) ?: continue
            if (entry.opt("enabled") != false) {
                check(name.matches(Regex("[a-zA-Z0-9_@-]{1,120}"))) { "invalid $group entry name" }
                disabled.put(name, JSONObject().put("enabled", false))
            }
        }
        return disabled.takeIf { it.length() > 0 }
    }

    fun plan(config: JSONObject, features: Map<String, CodexFeatureState>, catalogPath: String): CodexIsolationPlan {
        val keys = config.keys().asSequence().toSet()
        requireKey(keys, "model_catalog_json", "模型目录")
        requireKey(keys, "features", "功能开关")
        val overrides = JSONObject()
        for ((key, value) in settings()) {
            if (key in keys) overrides.put(key, value)
        }
        overrides.put("model_catalog_json", catalogPath)
        for (group in listOf("mcp_servers", "plugins")) {
            if (group in keys) disableEntries(config, group)?.let { overrides.put(group, it) }
        }
        val disabled = linkedSetOf<String>()
        for (capability in capabilities) {
            val expectedKey = capability.requiredConfigKey
            val known = capability.features.filter { it in features }
            val active = known.filter { features.getValue(it).stage != "removed" }
            val allRemoved = capability.features.isNotEmpty() && capability.features.all {
                features[it]?.stage == "removed"
            }
            if (expectedKey != null && expectedKey !in keys && !allRemoved) {
                throw failure("无法确认 Codex 已关闭「${capability.label}」：当前版本没有配置键 $expectedKey")
            }
            if (expectedKey == null && active.isEmpty() && !capability.modelCatalog && !allRemoved) {
                throw failure("无法确认 Codex 已关闭「${capability.label}」：当前版本没有对应的配置键或功能开关")
            }
            disabled += active
        }
        val featureOverrides = JSONObject()
        for (name in disabled) featureOverrides.put(name, false)
        if (featureOverrides.length() > 0) overrides.put("features", featureOverrides)
        return CodexIsolationPlan(overrides, disabled.toList())
    }
}

internal data class CodexIsolationPlan(
    val config: JSONObject,
    val disabledFeatures: List<String>,
)
