package com.mindtravel.reduction.app.desktopsuperagent.superagent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

internal class CodexFixture private constructor(val folder: File, val executable: File) : AutoCloseable {
    fun trace(): List<JSONObject> = File(folder, "trace.jsonl").takeIf(File::isFile)
        ?.readLines()?.filter(String::isNotBlank)?.map(::JSONObject).orEmpty()
    fun events(name: String) = trace().filter { it.optString("event") == name }
    override fun close() { folder.deleteRecursively() }

    companion object {
        private fun source(): File = listOf(
            File("../../plugin/model/support/test/fixtures/codex_app_server.py"),
            File("plugin/model/support/test/fixtures/codex_app_server.py"),
        ).firstOrNull(File::isFile) ?: error("codex fixture not found")

        private val features = listOf(
            "shell_tool", "unified_exec_tty", "shell_snapshot", "shell_snapshot_v2", "view_image", "sleep_tool", "defer_current_time_tool", "utc_environment_date", "apply_patch_freeform", "apply_patch_streaming_events", "apply_patch_preserve_line_endings", "web_search_request", "web_search_cached", "web_search_indexed_default", "standalone_web_search", "search_tool", "tool_search", "prefer_search_mcp", "defer_environment_context", "per_environment_context", "stable_environment_tools", "deferred_executor", "memories", "memory_tool", "chronicle", "external_agent_memory_import", "plugins", "remote_plugin", "plugin_hooks", "plugin_sharing", "recommended_plugins", "plugin_discovery_prefetch", "apps", "enable_mcp_apps", "catalog_apps_instructions", "apps_early_resource_discovery", "mcp_2026_07_28", "codex_apps_mcp_2026_07_28", "mcp_connection_sharing", "mcp_shared_repl_cwd", "mcp_lazy_stdio_startup", "skill_mcp_dependency_install", "omit_skill_descriptions", "skill_search", "skill_catalog_deltas", "compress_skill_paths", "skip_host_skill_discovery", "pathless_host_skills", "request_permissions_tool", "default_mode_request_user_input", "exec_permission_approvals", "write_stdin_approval", "token_budget", "current_time_reminder", "send_message_to_user_async", "send_async_message", "defer_async_user_messaging", "agent_message_board", "agent_message_board_mcp", "browser_use", "browser_use_external", "browser_use_full_cdp_access", "computer_use", "in_app_browser", "browser_annotation_api", "image_generation", "defer_image_generation", "js_repl", "js_repl_tools_only", "code_mode", "code_mode_only", "config_tools", "remote_control", "hooks", "multi_agent", "multi_agent_v2", "multi_agent_v2_dynamic_tools", "multi_agent_mode", "goals", "tool_suggest"
        )

        fun config(): JSONObject {
            val featuresJson = JSONObject()
            for (name in features) featuresJson.put(name, true)
            return JSONObject()
                .put("model_provider", "openai")
                .put("chatgpt_base_url", "https://chatgpt.com/backend-api/")
                .put("openai_base_url", JSONObject.NULL)
                .put("web_search", JSONObject.NULL)
                .put("notify", JSONArray().put("fixture-notify"))
                .put("instructions", "fixture instructions")
                .put("developer_instructions", "fixture developer instructions")
                .put("project_doc_max_bytes", 32768)
                .put("project_doc_fallback_filenames", JSONArray())
                .put("include_permissions_instructions", true)
                .put("include_apps_instructions", true)
                .put("include_collaboration_mode_instructions", true)
                .put("include_environment_context", true)
                .put("include_environment_context_time", true)
                .put("experimental_use_unified_exec_tool", true)
                .put("allow_login_shell", true)
                .put("skills", JSONObject())
                .put("memories", JSONObject())
                .put("tools", JSONObject())
                .put("mcp_servers", JSONObject())
                .put("plugins", JSONObject())
                .put("apps", JSONObject())
                .put("browser_use", JSONObject())
                .put("computer_use", JSONObject())
                .put("hooks", JSONObject())
                .put("goals", JSONObject())
                .put("model_catalog_json", JSONObject.NULL)
                .put("features", featuresJson)
        }

        fun create(scenario: JSONObject = JSONObject(), mutateConfig: (JSONObject) -> Unit = {}): CodexFixture {
            val folder = Files.createTempDirectory("codex-app-fixture-").toFile().canonicalFile
            File(folder, "codex_app_server.py").writeText(source().readText())
            val executable = File(folder, "codex.exe")
            executable.writeText("#!/bin/sh\nexec python3 \"\$(dirname \"\$0\")/codex_app_server.py\" \"\$@\"\n")
            Files.setPosixFilePermissions(executable.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            val config = config().also(mutateConfig)
            val data = JSONObject(scenario.toString())
            data.put("config", config)
            if (!data.has("final")) data.put("final", "完成")
            if (!data.has("turns")) data.put("turns", JSONArray().put(JSONArray().put("read")))
            if (!data.has("legacyTools")) data.put("legacyTools", data.getJSONArray("turns").length())
            File(folder, "fixture_config.json").writeText(data.toString())
            return CodexFixture(folder, executable)
        }
    }
}
