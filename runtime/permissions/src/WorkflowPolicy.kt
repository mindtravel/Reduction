package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.logging.diagnostics.Logs
import org.json.JSONObject
import java.io.File

/**
 * Workspace grants read from the user's workflow directory. Tool authorization no longer has a
 * tool-name list here: a provider registers its tools as groups and a ticket carries group ids.
 * An old `tools.json` is still opened without error and ignored, with one log line, so an upgrade
 * neither fails to start nor silently re-applies a stale list.
 */
object WorkflowPolicy {
    private data class Loaded(val workspaces: WorkspaceGrantSource)

    private fun bundled(path: String) = requireNotNull(javaClass.getResourceAsStream("/workflow/$path")) { "缺少工作流默认配置 $path" }
        .bufferedReader(Charsets.UTF_8).use { it.readText() }

    private val bundledWorkspaces by lazy {
        try { WorkspaceGrant.parse(JSONObject(bundled("workspaces.json"))) }
        catch (error: Exception) {
            Logs.add("内置工作区授权无法解析（${error.javaClass.simpleName}）")
            emptyMap()
        }
    }

    private fun load(dir: File?): Loaded {
        if (dir != null && File(dir, "tools.json").isFile)
            Logs.add("workflow/tools.json 已不再使用：工具授权改由工具组决定，此文件被忽略")
        val workspaces = WorkspaceGrantSource(dir?.let { File(it, "workspaces.json") }, bundledWorkspaces)
        return Loaded(workspaces)
    }

    private val defaults by lazy { load(null) }
    @Volatile private var installed: Loaded? = null

    fun useConfig(configDir: File) {
        installed = load(File(configDir, "workflow"))
    }

    fun workspace(project: String) = (installed ?: defaults).workspaces.forProject(project)

    fun cardGrant(project: String, default: WorkspaceGrant = WorkspaceGrant()): WorkspaceGrant =
        (installed ?: defaults).workspaces.forProject(project, default)

    fun personalProject(project: String) = workspace(project).personal
}

/** A config file is an optional override: a missing or unusable file never stops startup. */
fun readWorkflowFile(file: File, invalidSizeMessage: String, defaultSource: () -> String): String =
    readWorkflowFileOrNull(file, invalidSizeMessage) ?: defaultSource()

internal fun readWorkflowFileOrNull(file: File, invalidSizeMessage: String): String? {
    if (!file.isFile) return null
    if (file.length() !in 1..100000) {
        Logs.add("$invalidSizeMessage，已使用内置默认值")
        return null
    }
    val text = try { file.readText() } catch (error: Exception) {
        Logs.add("$invalidSizeMessage：无法读取（${error.javaClass.simpleName}），已使用内置默认值")
        return null
    }
    if (text.isBlank()) {
        Logs.add("$invalidSizeMessage：内容为空，已使用内置默认值")
        return null
    }
    return text
}
