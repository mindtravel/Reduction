package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.model.support.codex.CodexWire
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

        fun config(): JSONObject = JSONObject()
            .put("features", JSONObject(CodexWire.disabled.associateWith { false }))
            .put("web_search", "disabled")
            .put("model_provider", "openai")
            .put("chatgpt_base_url", "https://chatgpt.com/backend-api/")
            .put("notify", JSONArray())
            .put("mcp_servers", JSONObject())
            .put("plugins", JSONObject())
            .put("include_permissions_instructions", false)
            .put("include_apps_instructions", false)
            .put("include_collaboration_mode_instructions", false)
            .put("include_environment_context", false)
            .put("include_environment_context_time", false)
            .put("project_doc_max_bytes", 0)
            .put("skills", JSONObject().put("include_instructions", false))
            .put("memories", JSONObject().put("generate_memories", false).put("use_memories", false))
            .put("tools", JSONObject()
                .put("experimental_request_user_input", JSONObject().put("enabled", false))
                .put("update_plan", JSONObject().put("enabled", false)))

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
