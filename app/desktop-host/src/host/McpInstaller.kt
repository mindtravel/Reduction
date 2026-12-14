package com.mindtravel.reduction.app.desktophost.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.TimeUnit

internal class McpInstallFailure(message: String, val url: String? = null) : IllegalStateException(message)

internal data class McpScriptOutcome(val exitCode: Int, val output: String)

/** One installer for every MCP plugin: copy the packaged program, then run the same structured script. */
internal class McpInstaller(
    private val paths: McpPaths,
    private val env: Map<String, String> = System.getenv(),
    private val runScript: (List<String>, File, Map<String, String>) -> McpScriptOutcome = ::powershell
) {
    fun install(pluginId: String, plugins: List<JSONObject>) {
        val plugin = plugins.firstOrNull { it.optString("id") == pluginId }
            ?: throw McpInstallFailure("未找到插件：$pluginId")
        val declaration = plugin.optJSONObject("mcpServer")
            ?: throw McpInstallFailure("插件没有可安装的程序：$pluginId")
        val node = paths.node?.takeIf(File::isFile) ?: McpPaths.findNode(env)
        val npm = McpPaths.findNpm(node, env)
        if (node == null || npm == null) {
            throw McpInstallFailure("需要安装 Node.js", "https://nodejs.org/en/download")
        }
        copyProgram()
        val folders = plugins.mapNotNull { item ->
            val name = item.optString("id")
            val declaration = item.optJSONObject("mcpServer")
            if (name.startsWith("mcp-") && declaration != null &&
                (declaration.optJSONObject("account") != null || declaration.optJSONObject("key") != null))
                name.removePrefix("mcp-") else null
        }.distinct().sorted().joinToString(",")
        val assets = JSONArray()
        declaration.optJSONArray("assets")?.let { list ->
            for (index in 0 until list.length()) {
                val asset = list.getJSONObject(index)
                assets.put(JSONObject(asset.toString()).put("path", File(paths.home, asset.getString("file")).path))
            }
        }
        val manifest = File.createTempFile("reduction-mcp-install-", ".json")
        try {
            manifest.writeText(JSONObject().put("assets", assets).toString())
            val command = listOf(
                powershellPath(), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-File", File(paths.home, "install.ps1").path,
                "-HomeDir", paths.home.path,
                "-AccountsRoot", paths.accounts.path,
                "-AccountFolders", folders,
                "-ProbePath", paths.probe.path,
                "-ProbeValue", McpPaths.PROBE_VALUE,
                "-ManifestPath", manifest.path,
                "-Node", node.path
            )
            val outcome = runScript(command, paths.home, env)
            val json = runCatching {
                outcome.output.trim().lineSequence().lastOrNull { it.isNotBlank() }?.let(::JSONObject)
            }.getOrNull()
            if (outcome.exitCode != 0 || json?.optBoolean("ok") != true) {
                val code = json?.optString("code") ?: "install_failed"
                when (code) {
                    "node_required" -> throw McpInstallFailure("需要安装 Node.js",
                        json?.optString("url")?.takeIf(String::isNotBlank) ?: "https://nodejs.org/en/download")
                    "download_failed" -> throw McpInstallFailure("下载或校验插件程序失败，请重试")
                    else -> throw McpInstallFailure("安装依赖失败，请检查网络后重试")
                }
            }
            if (!paths.installed(declaration)) throw McpInstallFailure("安装结果无法确认，请重试")
        } finally {
            manifest.delete()
        }
    }

    private fun copyProgram() {
        val list = McpInstaller::class.java.getResourceAsStream("/mcp-files.txt")
            ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readLines() }
            ?: throw McpInstallFailure("安装程序缺少插件文件")
        for (relative in list) {
            if (relative.isBlank()) continue
            val bytes = McpInstaller::class.java.getResourceAsStream("/mcp/$relative")?.use { it.readBytes() }
                ?: throw McpInstallFailure("安装程序缺少文件：$relative")
            val target = File(paths.home, relative)
            target.parentFile?.mkdirs()
            Files.write(target.toPath(), bytes)
        }
    }

    private fun powershellPath(): String {
        val root = env["SystemRoot"] ?: "C:\\Windows"
        val bundled = File(root, "System32/WindowsPowerShell/v1.0/powershell.exe")
        return if (bundled.isFile) bundled.path else "powershell.exe"
    }

    private companion object {
        fun powershell(command: List<String>, directory: File, env: Map<String, String>): McpScriptOutcome {
            val process = ProcessBuilder(command).directory(directory).redirectErrorStream(true).apply {
                environment().putAll(env)
            }.start()
            process.outputStream.close()
            val output = StringBuilder()
            val reader = Thread({
                runCatching { process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { output.append(it.readText()) } }
            }, "mcp-install-output").apply { isDaemon = true; start() }
            val finished = process.waitFor(300, TimeUnit.SECONDS)
            if (!finished) {
                process.descendants().toList().reversed().forEach { runCatching { it.destroyForcibly() } }
                process.destroyForcibly()
                process.waitFor(10, TimeUnit.SECONDS)
            }
            reader.join(5000)
            return McpScriptOutcome(if (process.isAlive) -1 else process.exitValue(), output.toString())
        }
    }
}
