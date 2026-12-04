package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.logging.diagnostics.Logs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Config can narrow a role's compiled capability boundary. It cannot register arbitrary commands. */
enum class WorkflowRole(val id:String, val supported:Set<String>) {
    ASSISTANT("assistant",setOf("delegate_task")), ORCHESTRATOR("orchestrator",setOf("web_search")), WORKER("worker",setOf("read","read_workspace","web_search","github_repository","calculator","arxiv_pdf","alphaxiv_discover")),
    WINDOWS_API("windowsApiStaff",setOf("powershell","zhihu_cli")), WINDOWS_CODEX("windowsCodexStaff",setOf("zhihu_cli")),
    PERSONAL("personal",setOf("card","arxiv_pdf","alphaxiv_discover","read_selected_materials","organize_cards"))
}

object WorkflowPolicy {
    private data class Loaded(val tools:Map<WorkflowRole,Set<String>>, val workspaces:WorkspaceGrantSource)

    // 1.0.159 wrote these role names. 1.0.160 renamed them to orchestrator and worker.
    private val retiredRoleNames = mapOf("chief" to WorkflowRole.ORCHESTRATOR, "staff" to WorkflowRole.WORKER)

    private fun bundled(path:String) = requireNotNull(javaClass.getResourceAsStream("/workflow/$path")) { "缺少工作流默认配置 $path" }
        .bufferedReader(Charsets.UTF_8).use { it.readText() }
    private fun read(dir:File?, path:String): String = if (dir == null) bundled(path)
        else readWorkflowFile(File(dir, path), "工作流配置文件大小无效：$path") { bundled(path) }

    private val bundledTools by lazy { tools(JSONObject(bundled("tools.json")), null, "内置工具配置") }
    private val bundledWorkspaces by lazy {
        try { WorkspaceGrant.parse(JSONObject(bundled("workspaces.json"))) }
        catch (error: Exception) {
            Logs.add("内置工作区授权无法解析（${error.javaClass.simpleName}）")
            emptyMap()
        }
    }

    /** One role is one override: a missing or invalid list falls back to the bundled list. */
    private fun tools(config:JSONObject, fallback:Map<WorkflowRole,Set<String>>?, source:String):Map<WorkflowRole,Set<String>> {
        val known = WorkflowRole.entries.map { it.id }.toSet() + retiredRoleNames.keys
        val unknown = config.keys().asSequence().filter { it !in known }.toList()
        if (unknown.isNotEmpty()) Logs.add("$source 忽略未知角色：${unknown.joinToString("、")}")
        return WorkflowRole.entries.associateWith { role ->
            val alias = retiredRoleNames.entries.firstOrNull { it.value == role }?.key
            val key = when {
                config.has(role.id) -> role.id
                alias != null && config.has(alias) -> alias
                else -> null
            }
            val default = fallback?.get(role) ?: emptySet()
            if (key == null) default else roleTools(config.opt(key), role, key, default, source)
        }
    }

    private fun roleTools(value:Any?, role:WorkflowRole, key:String, fallback:Set<String>, source:String):Set<String> {
        val array = value as? JSONArray ?: run {
            Logs.add("$source 的 $key 不是工具数组，已使用内置默认值")
            return fallback
        }
        val values = (0 until array.length()).map { array.opt(it) as? String }
        if (values.any { it == null || it.isBlank() } || values.distinct().size != values.size) {
            Logs.add("$source 的 $key 含空值或重复项，已使用内置默认值")
            return fallback
        }
        val ids = values.filterNotNull()
        val accepted = ids.filter { it in role.supported }
        val dropped = ids - accepted.toSet()
        if (dropped.isNotEmpty()) Logs.add("$source 的 $key 忽略此角色不支持的工具：${dropped.joinToString("、")}")
        return accepted.toSet()
    }

    private fun load(dir:File?):Loaded {
        val tools = if (dir == null) bundledTools else {
            val config = try { JSONObject(read(dir, "tools.json")) } catch (error: Exception) {
                Logs.add("工作流工具配置无法解析（${error.javaClass.simpleName}），已使用内置默认值")
                null
            }
            if (config == null) bundledTools else tools(config, bundledTools, "工作流工具配置")
        }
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
        when {
            !allows(WorkflowRole.PERSONAL, "card") -> grant.copy(card = emptySet())
            project != "personal" -> grant.copy(card = grant.card - "edit")
            else -> grant
        }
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
