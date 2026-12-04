package com.mindtravel.reduction.runtime.permissions

import org.json.JSONObject
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

/** Config can narrow a role's compiled capability boundary. It cannot register arbitrary commands. */
enum class WorkflowRole(val id:String, val supported:Set<String>) {
    ASSISTANT("assistant",setOf("delegate_task")), ORCHESTRATOR("orchestrator",setOf("web_search")), WORKER("worker",setOf("read","read_workspace","web_search","github_repository","calculator","arxiv_pdf","alphaxiv_discover")),
    WINDOWS_API("windowsApiStaff",setOf("powershell","zhihu_cli")), WINDOWS_CODEX("windowsCodexStaff",setOf("zhihu_cli")),
    PERSONAL("personal",setOf("card","arxiv_pdf","alphaxiv_discover","read_selected_materials","organize_cards"))
}

object WorkflowPolicy {
    private data class Loaded(val tools:Map<WorkflowRole,Set<String>>, val workspaces:WorkspaceGrantSource)
    private fun bundled(path:String) = requireNotNull(javaClass.getResourceAsStream("/workflow/$path")) { "缺少工作流默认配置 $path" }
        .bufferedReader(Charsets.UTF_8).use { it.readText() }
    private fun read(dir:File?, path:String): String = if (dir == null) bundled(path)
        else readWorkflowFile(File(dir, path), "工作流配置文件大小无效：$path") { bundled(path) }
    private fun load(dir:File?):Loaded {
        val config=JSONObject(read(dir,"tools.json"))
        require(config.keys().asSequence().toSet()==WorkflowRole.entries.map { it.id }.toSet()) { "角色清单与协议不符" }
        val tools=WorkflowRole.entries.associateWith { role ->
            val array=config.getJSONArray(role.id)
            val ids=(0 until array.length()).map { array.getString(it) }
            require(ids.distinct().size==ids.size && role.supported.containsAll(ids)) { "角色工具越界：${role.id}" }
            ids.toSet()
        }
        val assignments = JSONObject(read(dir, "workspaces.json"))
        val workspaces = WorkspaceGrantSource(dir?.let { File(it, "workspaces.json") }, WorkspaceGrant.parse(assignments))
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

fun readWorkflowFile(file: File, invalidSizeMessage: String, defaultSource: () -> String): String {
    if (!file.isFile) {
        Files.createDirectories(file.parentFile.toPath())
        val temporary = Files.createTempFile(file.parentFile.toPath(), ".seed-", ".tmp")
        try {
            temporary.toFile().writeText(defaultSource())
            try { Files.move(temporary, file.toPath()) } catch (_: FileAlreadyExistsException) { }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
    require(file.length() in 1..100000) { invalidSizeMessage }
    return file.readText()
}
