package com.mindtravel.reduction.app.desktophost.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The only place that names the MCP installation, account root and account files. */
internal data class McpPaths(val home: File, val accounts: File, val node: File?) {
    val cli get() = File(home, "mcp.mjs")
    val probe get() = File(accounts, "probe")

    fun declaration(plugin: JSONObject): JSONObject? {
        val id = plugin.optString("id")
        val declaration = plugin.optJSONObject("mcpServer") ?: return null
        if (!id.startsWith("mcp-")) return null
        val server = JSONObject(declaration.toString()).put("id", id.removePrefix("mcp-"))
        val directory = File(accounts, id.removePrefix("mcp-"))
        declaration.optJSONObject("account")?.let { account ->
            val resolved = JSONObject(account.toString()).put("dir", directory.path)
            account.optJSONObject("files")?.let { files ->
                val paths = JSONObject()
                for (key in files.keys()) paths.put(key, File(directory, files.getString(key)).path)
                resolved.put("files", paths)
            }
            server.put("account", resolved)
        }
        declaration.optJSONObject("key")?.let { key ->
            val header = key.optString("header").trim()
            val environment = key.optString("environment").trim()
            val format = key.optString("format")
            require(header.isNotEmpty() != environment.isNotEmpty()) {
                "服务密钥声明只能选择请求头或环境变量之一：$id"
            }
            if (header.isNotEmpty()) require(format.contains("{key}")) {
                "服务密钥请求头缺少格式占位符：$id"
            }
            server.put("key", JSONObject(key.toString()).put("path", File(directory, McpKeyStore.FILE).path))
        }
        declaration.optJSONArray("assets")?.let { assets ->
            val resolved = JSONObject()
            for (index in 0 until assets.length()) {
                val asset = assets.getJSONObject(index)
                resolved.put(asset.getString("name"),
                    JSONObject(asset.toString()).put("path", File(home, asset.getString("file")).path))
            }
            server.put("assets", resolved)
        }
        return server
    }

    fun config(plugins: List<JSONObject>): JSONObject {
        val servers = JSONObject()
        for (plugin in plugins) declaration(plugin)?.let { servers.put(it.getString("id"), it) }
        return JSONObject()
            .put("home", home.path)
            .put("probe", JSONObject().put("path", probe.path).put("value", PROBE_VALUE))
            .put("servers", servers)
    }

    fun installed(declaration: JSONObject): Boolean {
        val executable = node ?: return false
        if (!executable.isFile || !cli.isFile) return false
        if (!File(home, "node_modules/@modelcontextprotocol/sdk/package.json").isFile) return false
        val launch = declaration.optJSONObject("launch")
        if (launch?.optString("type") == "worker" &&
            !File(home, "node_modules/" + launch.getString("module") + "/package.json").isFile) return false
        val assets = declaration.optJSONArray("assets") ?: JSONArray()
        for (index in 0 until assets.length()) {
            if (!File(home, assets.getJSONObject(index).getString("file")).isFile) return false
        }
        return true
    }

    companion object {
        const val PROBE_VALUE = "account-isolation"

        fun windows(env: Map<String, String> = System.getenv()): McpPaths? {
            val local = env["LOCALAPPDATA"] ?: return null
            val profile = env["USERPROFILE"] ?: env["HOME"] ?: return null
            return McpPaths(File(local, "ReductionMCP"), File(profile, ".reduction-mcp-accounts"), findNode(env))
        }

        fun findNode(env: Map<String, String> = System.getenv()): File? {
            env["REDUCTION_NODE"]?.let { configured -> File(configured).takeIf(File::isFile)?.let { return it } }
            runCatching {
                val jar = File(McpPaths::class.java.protectionDomain.codeSource.location.toURI())
                File(jar.parentFile?.parentFile, "card-runtime/node/node.exe")
            }.getOrNull()?.takeIf(File::isFile)?.let { return it }
            return env["PATH"].orEmpty().split(File.pathSeparator)
                .map { File(it, "node.exe") }.firstOrNull(File::isFile)
        }

        fun findNpm(node: File?, env: Map<String, String> = System.getenv()): File? {
            node?.parentFile?.let { File(it, "npm.cmd") }?.takeIf(File::isFile)?.let { return it }
            return env["PATH"].orEmpty().split(File.pathSeparator)
                .map { File(it, "npm.cmd") }.firstOrNull(File::isFile)
        }
    }
}

/** A service key is one protected file beside the account credentials, never in the plugin catalogue. */
internal class McpKeyStore(
    private val accounts: File,
    private val beforeSave: () -> Unit = {}
) {
    private fun file(id: String) = File(File(accounts, id), FILE)

    fun configured(id: String): Boolean = runCatching {
        val target = file(id)
        target.isFile && target.readText().trim().isNotEmpty()
    }.getOrDefault(false)

    fun save(id: String, value: String) {
        require(value.isNotBlank() && value.length <= 4096 && '\n' !in value && '\r' !in value) {
            "密钥格式无效"
        }
        beforeSave()
        val target = file(id)
        target.parentFile.mkdirs()
        val temporary = File(target.parentFile, ".key.tmp")
        Files.writeString(temporary.toPath(), value)
        try {
            Files.move(temporary.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun clear(id: String) {
        Files.deleteIfExists(file(id).toPath())
    }

    companion object { const val FILE = "key" }
}
