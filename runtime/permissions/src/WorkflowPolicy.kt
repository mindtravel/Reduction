package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.io.EntryFile
import com.mindtravel.reduction.runtime.api.io.RetiredNames
import com.mindtravel.reduction.runtime.api.io.SavePolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Config can narrow a role's compiled capability boundary. It cannot register arbitrary commands.
 *
 * The Windows roles read both spellings, but the bundled file and profile template still
 * write the retired `...Staff` keys: a Stable that has not learned the new keys would drop
 * the whole entry and fall back to its bundled tools. Move the templates to [id] only after
 * that Stable ships.
 */
enum class WorkflowRole(val id:String, val retiredIds:Set<String> = emptySet()) {
    ASSISTANT("assistant"), ORCHESTRATOR("orchestrator"), WORKER("worker"),
    WINDOWS_API("windowsApiWorker",setOf("windowsApiStaff")),
    WINDOWS_CODEX("windowsCodexWorker",setOf("windowsCodexStaff")),
    PERSONAL("personal");

    /** The one bundled role table; the user's tools.json may only narrow it. */
    val supported: Set<String> get() = BundledWorkflow.supported(this)
}

private object BundledWorkflow {
    private val config: JSONObject by lazy {
        requireNotNull(WorkflowRole::class.java.getResourceAsStream("/workflow/tools.json")) { "缺少工作流默认配置 tools.json" }
            .bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    }

    fun supported(role: WorkflowRole): Set<String> {
        val array = config.optJSONArray(role.id)
            ?: role.retiredIds.firstNotNullOfOrNull { config.optJSONArray(it) }
            ?: return emptySet()
        return (0 until array.length()).map(array::getString).toSet()
    }
}

object WorkflowPolicy {
    private data class Loaded(val tools:Map<WorkflowRole,Set<String>>, val workspaces:WorkspaceGrantSource)

    private fun bundled(path:String) = requireNotNull(javaClass.getResourceAsStream("/workflow/$path")) { "缺少工作流默认配置 $path" }
        .bufferedReader(Charsets.UTF_8).use { it.readText() }

    private val retiredRoleAliases = RetiredNames.of("role") + WorkflowRole.entries
        .flatMap { role -> role.retiredIds.map { it to role.id } }.toMap()

    /** The user edits this file; the program only reads it. 1.0.159 samples use chief/staff. */
    private val toolsFile = EntryFile<Set<String>>(
        name = "tools.json",
        writes = 1,
        reads = 1..1,
        parse = { key, value -> parseRole(key, value, "工作流工具配置") },
        render = { JSONArray(it.sorted()) },
        onUnreadableSave = SavePolicy.Refuse,
        report = { Logs.add(it) }
    )

    private fun renameRetiredRoles(json: JSONObject): JSONObject {
        for ((retired, current) in retiredRoleAliases) {
            if (!json.has(retired)) continue
            val value = json.remove(retired)
            if (!json.has(current)) json.put(current, value)
        }
        return json
    }

    /** One role is one entry: a missing or invalid entry falls back to the bundled list for that role. */
    private fun parseRole(key:String, value:Any?, source:String):Set<String> {
        val role = WorkflowRole.entries.firstOrNull { it.id == key } ?: throw IllegalArgumentException("未知角色")
        val array = value as? JSONArray ?: throw IllegalArgumentException("不是工具数组")
        val values = (0 until array.length()).map { array.opt(it) as? String ?: throw IllegalArgumentException("含非字符串工具") }
        if (values.any { it.isBlank() } || values.distinct().size != values.size) throw IllegalArgumentException("含空值或重复项")
        val accepted = values.filter { it in role.supported }
        val dropped = values - accepted.toSet()
        if (dropped.isNotEmpty()) Logs.add("$source 的 $key 忽略此角色不支持的工具：${dropped.joinToString("、")}")
        return accepted.toSet()
    }

    private val bundledTools by lazy { WorkflowRole.entries.associateWith { it.supported } }
    private val bundledWorkspaces by lazy {
        try { WorkspaceGrant.parse(JSONObject(bundled("workspaces.json"))) }
        catch (error: Exception) {
            Logs.add("内置工作区授权无法解析（${error.javaClass.simpleName}）")
            emptyMap()
        }
    }

    private fun loadTools(dir:File?):Map<WorkflowRole,Set<String>> {
        if (dir == null) return bundledTools
        val file = File(dir, "tools.json")
        if (!file.isFile) return bundledTools
        val document = toolsFile.readDocument(file) ?: throw IllegalStateException("tools.json 无法读取，拒绝回退到内置工具")
        val parsed = toolsFile.parseEntriesStrict(renameRetiredRoles(document))
        return WorkflowRole.entries.associateWith { role -> parsed[role.id] ?: bundledTools[role] ?: emptySet() }
    }

    private fun load(dir:File?):Loaded {
        val tools = loadTools(dir)
        val workspaces = WorkspaceGrantSource(dir?.let { File(it, "workspaces.json") }, bundledWorkspaces)
        return Loaded(tools,workspaces)
    }
    private val defaults by lazy { load(null) }
    @Volatile private var installed:Loaded?=null
    fun useConfig(configDir:File) {
        installed=load(File(configDir,"workflow"))
    }
    fun workspace(project: String) = (installed ?: defaults).workspaces.forProject(project)
    fun cardGrant(project: String, default: WorkspaceGrant = WorkspaceGrant()): WorkspaceGrant =
        (installed ?: defaults).workspaces.forProject(project, default).let { grant ->
            if (!allows(WorkflowRole.PERSONAL, "card")) grant.copy(card = emptySet()) else grant
        }
    fun personalProject(project: String) = workspace(project).personal
    fun allows(role:WorkflowRole,tool:String) = tool in (installed ?: defaults).tools.getValue(role)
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
