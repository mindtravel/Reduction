package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.tool.support.writePrivateText
import com.mindtravel.reduction.runtime.config.AppSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * The one local configuration profile for the delivery benchmark and the Windows preview.
 * Both consumers copy these files and substitute the same DeepSeek credential, so neither
 * path invents defaults in code.
 */
object ProfileTemplate {
    const val CREDENTIAL_PLACEHOLDER = "\${DEEPSEEK_API_KEY}"
    const val DIRECTORY = "dev/local/profile-template"
    const val EXAMPLE_DIRECTORY = "dev/local/profile-template.example"
    private val REQUIRED = listOf("integrations.json", "workflow/tools.json", "workflow/workspaces.json", "settings.json")

    fun requireDirectory(directory: File): File {
        val missing = REQUIRED.filter { !File(directory, it).isFile }
        require(missing.isEmpty()) {
            "配置模板缺失：${directory.absolutePath} 缺少 ${missing.joinToString("、")}。" +
                "请把 $EXAMPLE_DIRECTORY 复制为 $DIRECTORY 并填写凭据。"
        }
        return directory
    }

    fun fromEnvironment(): String = resolve(
        System.getenv("REDUCTION_TEST_DEEPSEEK_AUTH_FILE"),
        System.getenv("DEEPSEEK_API_KEY"),
    )

    fun resolve(authFile: String?, environmentKey: String?): String {
        if (authFile.isNullOrBlank()) {
            return requireNotNull(environmentKey?.takeIf(String::isNotBlank)) {
                "配置模板需要 DeepSeek 凭据：请设置 REDUCTION_TEST_DEEPSEEK_AUTH_FILE 或 DEEPSEEK_API_KEY"
            }
        }
        try {
            val path = Path.of(authFile)
            require(path.isAbsolute && Files.isRegularFile(path))
            val rows = JSONObject(Files.readString(path))
            val entry = requireNotNull(rows.optJSONObject("deepseek")) { "missing deepseek entry" }
            require(entry.optString("type") == "api") { "deepseek entry is not an api credential" }
            return requireNotNull(entry.optString("key").takeIf(String::isNotBlank)) { "empty deepseek key" }
        } catch (_: Exception) {
            // Parser messages may quote the credential; keep this failure independent of its contents.
            throw IllegalArgumentException(
                "The supplied OpenCode auth file needs a readable deepseek entry with type=api and a nonempty key")
        }
    }

    fun settings(directory: File, credential: String): AppSettings =
        AppSettings.fromJson(substituted(JSONObject(File(requireDirectory(directory), "settings.json").readText()), credential).toString())

    fun materializeConfig(directory: File, config: File, credential: String, seal: ((String) -> String)? = null) {
        val template = requireDirectory(directory)
        val workflow = File(config, "workflow").apply { mkdirs() }
        File(template, "workflow/tools.json").copyTo(File(workflow, "tools.json"), overwrite = true)
        File(template, "workflow/workspaces.json").copyTo(File(workflow, "workspaces.json"), overwrite = true)
        val integrations = substituted(JSONObject(File(template, "integrations.json").readText()), credential) as JSONObject
        if (seal != null) sealCredentials(integrations, seal)
        writePrivateText(File(config, "integrations.json").toPath(), integrations.toString(2))
    }

    private fun substituted(value: Any?, credential: String): Any? = when (value) {
        is JSONObject -> JSONObject().also { out ->
            value.keySet().forEach { key -> out.put(key, substituted(value.get(key), credential)) }
        }
        is JSONArray -> JSONArray().also { out ->
            for (index in 0 until value.length()) out.put(substituted(value.get(index), credential))
        }
        is String -> value.replace(CREDENTIAL_PLACEHOLDER, credential)
        else -> value
    }

    private fun sealCredentials(value: JSONObject, seal: (String) -> String) {
        for (key in value.keySet().toList()) {
            when (val child = value.get(key)) {
                is String -> if (key == "sealedCredential" && child.isNotEmpty()) value.put(key, seal(child))
                is JSONObject -> sealCredentials(child, seal)
                is JSONArray -> for (index in 0 until child.length()) {
                    (child.get(index) as? JSONObject)?.let { sealCredentials(it, seal) }
                }
            }
        }
    }
}
