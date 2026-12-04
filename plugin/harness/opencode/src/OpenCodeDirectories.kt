package com.mindtravel.reduction.plugin.harness.opencode

import com.mindtravel.reduction.runtime.platform.PlatformPaths
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** The implicit workspace is a single private child, never a grant to the application data root. */
internal class OpenCodeDirectories(data: File, privateRoots: List<File>, private val platform: PlatformPaths) {
    private val data = data.canonicalFile
    val root = File(this.data, "opencode")
    private val workspace = File(root, "workspace")
    private val privateRoots = (privateRoots + this.data).map { it.canonicalFile }.distinct()

    data class Selection(val directory: File, val managed: Boolean, val excluded: List<File>)

    fun select(requested: String?, settings: WorkspaceDirectoryGrants, write: Boolean): Selection {
        if (requested.isNullOrBlank()) return Selection(managedDirectory(create = true), true, emptyList())
        val directory = platform.localPath(requested).canonicalFile
        denyPrivate(directory)
        val grant = settings.agentDirectories.singleOrNull { platform.localPath(it.path).canonicalFile == directory }
            ?: throw ToolProblem("permission", "OpenCode 目录尚未获得宿主授权")
        if (write && !grant.writable) throw ToolProblem("permission", "OpenCode 目录当前为只读")
        require(directory.isDirectory) { "OpenCode 授权目录不可用" }
        val excluded = (settings.agentDirectories.map { platform.localPath(it.path).canonicalFile } + privateRoots)
            .filter { it != directory && it.toPath().startsWith(directory.toPath()) }.distinct()
        return Selection(directory, false, excluded)
    }

    fun checkStored(path: String, managed: Boolean, settings: WorkspaceDirectoryGrants): File {
        val directory = platform.localPath(path).canonicalFile
        if (managed) {
            if (directory != managedDirectory(create = false))
                throw ToolProblem("permission", "OpenCode 内部工作目录身份不匹配")
        } else {
            denyPrivate(directory)
            if (settings.agentDirectories.none { platform.localPath(it.path).canonicalFile == directory })
                throw ToolProblem("permission", "OpenCode 运行目录的读取授权已撤销")
        }
        return directory
    }

    fun prepareRoot() {
        checkDirectory(data, create = false)
        checkDirectory(root, create = true)
    }

    fun visibleResult(result: JSONObject, settings: WorkspaceDirectoryGrants, stopping: Boolean): JSONObject {
        val managed = result.opt("managedWorkspace") == true
        if (!stopping || managed) checkStored(result.getString("directory"), managed, settings)
        val reportedPath = result.optString("directory")
        result.remove("managedWorkspace")
        if (managed) {
            result.remove("directory")
            result.put("workspace", "internal")
            return conceal(result, pathAliases(reportedPath)) as JSONObject
        }
        return result
    }

    fun hiddenMessage(message: String): String = conceal(message, emptyList()) as String

    private fun pathAliases(path: String): List<String> {
        if (path.isEmpty()) return emptyList()
        val forward = path.replace('\\', '/')
        val aliases = mutableListOf(path, forward, path.replace("\\", "\\\\"))
        if (forward.length > 2 && forward[1] == ':' && forward[2] == '/')
            aliases += "/mnt/" + forward[0].lowercaseChar() + forward.substring(2)
        return aliases.distinct()
    }

    private fun conceal(value: Any, reported: List<String>): Any {
        val paths = (reported + pathAliases(workspace.path) + pathAliases(root.path) + pathAliases(data.path))
            .distinct().sortedByDescending(String::length)
        fun replace(item: Any): Any = when (item) {
            is String -> paths.fold(item) { text, path -> text.replace(path, "[应用内部目录]", ignoreCase = true) }
            is JSONObject -> JSONObject().also { output -> item.keySet().forEach { key -> output.put(key, replace(item.get(key))) } }
            is JSONArray -> JSONArray().also { output -> repeat(item.length()) { output.put(replace(item.get(it))) } }
            else -> item
        }
        return replace(value)
    }

    private fun denyPrivate(directory: File) {
        if (privateRoots.any { directory.toPath().startsWith(it.toPath()) })
            throw ToolProblem("permission", "OpenCode 不能使用应用私有目录作为项目")
    }

    private fun managedDirectory(create: Boolean): File {
        for (directory in listOf(data, root, workspace)) {
            checkDirectory(directory, create && directory != data)
        }
        return workspace
    }

    private fun checkDirectory(directory: File, create: Boolean) {
        val path = directory.toPath()
        if (create && !Files.exists(path, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(path) }
            catch (_: java.nio.file.FileAlreadyExistsException) { /* Validate the concurrent creator below. */ }
            catch (_: java.io.IOException) { throw ToolProblem("permission", "OpenCode 内部工作目录无法创建") }
        }
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, NOFOLLOW_LINKS) || directory.canonicalFile != directory)
            throw ToolProblem("permission", "OpenCode 内部工作目录不可用或已被替换")
    }
}
