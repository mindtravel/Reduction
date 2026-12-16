package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.managed

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool

import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.CardEffect

import com.mindtravel.reduction.runtime.api.workflow.ShellWorkspace
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellMount
import com.mindtravel.reduction.runtime.api.workflow.ticketWorkspaceLayout
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun verifyWorkspacePermissions(temp: File) {
    verifyCardWriteRoleBoundary(temp)
    val full = setOf("read", "deliver", "edit", "export")
    val allowedTitle = "实验室/原单"
    val named = WorkspaceGrant(card = full, cardNames = setOf(allowedTitle))
    val deniedTools = setOf("web_search")
    check(WorkspaceGrant.parse(JSONObject().put("fixture", "personal")).isEmpty())
    check(WorkspaceGrant.parse(JSONObject().put("fixture",
        JSONObject().put("denyTools", JSONArray(listOf("read_workspace"))))).isEmpty())

    val project = File(temp, "workspace-permissions").apply { mkdirs() }
    val privateDir = File(project, "host").apply { mkdirs() }
    val other = File(project, "other-workspace").apply { mkdirs() }
    val input = File(project, "input.md").apply { writeText("paper") }
    val privateInput = File(privateDir, "approval").apply { writeText("private") }
    val otherInput = File(other, "other.md").apply { writeText("another project") }
    val mounts = CardSources(File(temp, "policy-card-mounts.json").apply {
        writeText(JSONObject().put("实验室", project.canonicalPath).toString())
    })
    val dirs = listOf(AgentDirectory(project.path, WorkspacePermission.READ, projectId = "personal"), AgentDirectory(other.path, WorkspacePermission.WRITE, projectId = "other"))
    var settings = AppSettings(agentDirectories = dirs)
    var live = named
    var active = true
    // The same ticketWorkspaceLayout the Shell uses decides what a file tool can open: a ticket
    // that named only 甲 cannot reach 乙, and one that named both can reach both.
    fun ticketRoots(names: List<String>): List<Pair<java.nio.file.Path, Boolean>> {
        val authorized = dirs.map { WorkspaceShellMount(File(it.path).toPath(), it.access, it.protectGit, name = it.projectId) }
        val layout = ticketWorkspaceLayout(names, authorized,
            ShellWorkspace(project.canonicalFile.toPath(), com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission.READ))
        return (listOf(layout.workspace) + layout.also).map { it.source to it.writable }
    }
    val policy = WorkspaceCardPolicy(DesktopRuntime.company, "personal", project, { settings }, mounts, listOf(privateDir),
        roots = { ticketRoots(listOf("personal")) }, permissions = { live })
    val workspace = WorkspaceTools({ live }) { if (!active) throw ToolProblem("permission", "binding changed") }
    var called = 0
    val fields = listOf("list", "source", "deliver", "attach", "rename").map { ToolParam(it, it, false) }
    val card = object : ChatTool {
        override val spec = ToolSpec("card", "card", listOf(ToolParam("do", "operation", jsonType = JsonType.Object, fields = fields)))
        override fun execute(argumentsJson: String): String = (++called).toString()
    }
    workspace.registerCard(card, policy)
    val permissions = policy.cardPermissions()
    check(permissions.getJSONArray("card").length() == 4)
    check(permissions.getJSONArray("cardNames").toList() == listOf(allowedTitle))
    check(permissions.getString("library") == "personal")
    check(workspace.tools.single().spec.description.contains(allowedTitle))
    check(workspace.tools.single().spec.description.contains("cardNames"))
    val search = ToolSpec("web_search", "web_search", emptyList())
    workspace.register(search, "search", { true }) { (++called).toString() }
    val stale = workspace.tools.associateBy { it.spec.name }
    var searchEnabled = false
    val workspaceWithDisabledSearch = WorkspaceTools({ live }) {}
    workspaceWithDisabledSearch.register(search, "search", { searchEnabled }) { error("Unexpected call") }
    check(runCatching {
        workspaceWithDisabledSearch.register(search, "duplicate", { false }) { error("Unexpected duplicate call") }
    }.exceptionOrNull() is IllegalArgumentException)
    // Declarations stay stable for the model; a disabled tool is refused when called.
    check(workspaceWithDisabledSearch.tools.single().spec.name == "web_search")
    check(runCatching { workspaceWithDisabledSearch.tools.single().execute("{}") }
        .exceptionOrNull().let { it is ToolProblem && it.code == "permission" })
    searchEnabled = true

    fun args(key: String, value: Any, name: String = allowedTitle) =
        JSONObject().put("card", name).put("do", JSONObject().put(key, value))
    fun denied(block: () -> Unit) {
        val before = called
        val error = runCatching(block).exceptionOrNull()
        check(error is ToolProblem && error.code == "permission" && called == before) { "call was not denied: $error" }
    }
    check(workspace.invoke("card",args("attach",input.name)) == "1")
    workspace.authorize("card",args("source", true).put("deliverable","host-slot"))
    // Renaming only changes the leaf; the destination is the same folder plus the new name. The
    // same shape with the already-granted leaf is accepted, so the denial below is about the name
    // the grant does not cover, not about the request being malformed.
    workspace.authorize("card",args("rename","原单"))
    denied { workspace.authorize("card",args("rename","未授权")) }
    denied { workspace.authorize("card",args("moveFolder","未授权")) }
    denied { workspace.invoke("card",args("source",true,"实验室/未授权")) }
    denied { workspace.invoke("card",args("list",true)) }
    denied { workspace.invoke("card",args("attach",privateInput.path)) }
    denied { workspace.invoke("card",args("attach",otherInput.path)) }
    val importArgs = args("importMarkdown","host/approval")
    importArgs.getJSONObject("do").put("source","实验室")
    denied { workspace.invoke("card",importArgs) }
    live = named.copy(card=setOf("read"), denyTools=deniedTools)
    check(policy.cardPermissions().getJSONArray("card").toList() == listOf("read"))
    check(stale.getValue("card").spec.description.contains("\"card\":[\"read\"]"))
    // Declarations stay stable; a denied tool is refused at call time (below).
    check(workspace.tools.map { it.spec.name } == listOf("card","web_search"))
    check(stale.getValue("card").spec.parameters.single().fields.map { it.name } == listOf("source"))
    denied { stale.getValue("card").execute(args("attach",input.path).toString()) }
    denied { stale.getValue("web_search").execute("{}") }
    denied { workspace.requireEnabled("web_search") }
    check(workspace.invoke("card",args("source",true)) == "2")

    live = WorkspaceGrant(card=full)
    check(policy.cardPermissions().getJSONArray("cardNames").toList() == listOf(allowedTitle))
    denied { workspace.invoke("card",args("source",true,"新授权")) }
    live = named.copy(cardNames = setOf("实验室/另一张卡"))
    check(policy.cardPermissions().getJSONArray("cardNames").length() == 0)
    denied { workspace.invoke("card",args("source",true)) }
    // A ticket that named both workspaces can attach a file from either; one that named only one
    // still refuses the other (the `denied attach otherInput` above). Reads never inherit write
    // access, so a file under a read-only workspace still refuses writes.
    val readable = File(other, "readable.md").apply { writeText("readable") }
    val readOnlyBound = File(project, input.name)
    live = WorkspaceGrant(card = full)
    val multi = WorkspaceCardPolicy(DesktopRuntime.company, "personal", project, { settings }, mounts, listOf(privateDir),
        roots = { ticketRoots(listOf("personal", "other")) }, permissions = { live })
    check(multi.requireFile(readable) == readable.canonicalFile) { "A second authorized root was not readable" }
    check(multi.requireFile(readOnlyBound) == readOnlyBound.canonicalFile) { "The bound root stopped reading" }
    check(runCatching { multi.requireWritable(readOnlyBound) }.exceptionOrNull() is ToolProblem) {
        "A write under a read-only root was not refused"
    }
    check(runCatching { multi.requireWritable(readable) }.exceptionOrNull() == null) {
        "A write under a writable root was refused"
    }
    fun attachThrough(policy: WorkspaceCardPolicy): WorkspaceTools {
        val tools = WorkspaceTools({ live }) {}
        var calls = 0
        val card = object : ChatTool {
            override val spec = ToolSpec("card", "card", listOf(ToolParam("do", "operation", jsonType = JsonType.Object, fields = fields)))
            override fun execute(argumentsJson: String): String = (++calls).toString()
        }
        tools.registerCard(card, policy)
        return tools
    }
    val multiTools = attachThrough(multi)
    check(multiTools.invoke("card", args("attach", input.path)) == "1") { "甲 attach 被误拒" }
    check(multiTools.invoke("card", args("attach", readable.path)) == "2") { "乙 attach 被误拒" }
    // A read-only 乙 can still be attached (the attach reads the file) but never written.
    val readOnlyOther = WorkspaceCardPolicy(DesktopRuntime.company, "personal", project, { settings }, mounts, listOf(privateDir),
        roots = { ticketRoots(listOf("other")).map { (path, _) -> path to false } }, permissions = { live })
    check(readOnlyOther.requireFile(readable) == readable.canonicalFile) { "A read-only workspace was not readable" }
    check(runCatching { readOnlyOther.requireWritable(readable) }.exceptionOrNull() is ToolProblem) {
        "A write under a read-only workspace was not refused"
    }
    check(attachThrough(readOnlyOther).invoke("card", args("attach", readable.path)) == "1") {
        "A read-only workspace could not attach its file"
    }
    settings = settings.copy(agentDirectories = listOf(AgentDirectory(other.path, WorkspacePermission.WRITE, projectId="personal")))
    denied { policy.requireFile(input) }
    active = false
    denied { workspace.invoke("card",args("source",true)) }
}

private fun verifyCardWriteRoleBoundary(temp: File) {
    val root = File(temp, "card-role-boundary").apply { mkdirs() }
    val cards = testCards(File(root, "library"))
    val title = "QA/Role boundary"
    val id = cards.create(title, "original role boundary bytes").value
    val settings = AppSettings(agentDirectories = listOf(AgentDirectory(root.path, WorkspacePermission.WRITE, projectId = "research")))
    val grant = WorkspaceGrant(personal = true, card = setOf("read", "deliver", "export"))
    val policy = WorkspaceCardPolicy(DesktopRuntime.company, "research", root, { settings }, CardSources(File(root, "mounts")), emptyList(), permissions = { grant })
    val catalog = WorkspaceTools({ grant }) {}
    val card = CardTool(cards, CardFiles(DesktopRuntime.company, cards, File(root, "exports")), settings, prompts = com.mindtravel.reduction.plugin.skill.PromptPack, libraryRoot = root)
    val managed = card.managed(policy)
    managed.register(catalog, { card }, { "role-boundary" }, { _, _ -> }, { _, _ -> })
    val registry = ToolRegistry(catalog.tools)
    val before = cards.resolve(id)
    val beforeCards = cards.list().associate { it.id to cards.resolve(it.id) }
    val beforeTrash = cards.trashListJson()
    val source = registry.executeWithOutcome("card", JSONObject().put("card", id).toString())
    check(source.status == ToolExecution.Status.SUCCEEDED && JSONObject(source.text).getString("source").contains("original role boundary bytes"))
    check(!policy.enabled(CardEffect.EDIT) && !policy.bashCanMutateCards)
    check("edit" !in policy.cardPermissions().getJSONArray("card").toList())
    val fields = catalog.tools.single().spec.parameters.single { it.name == "do" }.fields.map { it.name }
    check(catalog.tools.single().spec.parameters.single { it.name=="do" }.fields.single { it.name=="action" }.choices ==
        listOf("table.range.describe","table.reconcile"))
    check(fields.none { field -> CardAction.entries.any { it.field == field && it.effect == CardEffect.EDIT } })
    for (action in CardAction.entries.filter { it.effect == CardEffect.EDIT }) {
        val op = if ("action" in action.arguments) JSONObject().put("action", action.field) else JSONObject().put(action.field, "fixture")
        val denied = runCatching { policy.check(JSONObject().put("card", title).put("do", op)) }.exceptionOrNull()
        check(denied is ToolProblem && denied.code == "permission") { "A grant without edit allowed " + action.field }
    }
    val bodyRevision = JSONObject(source.text).getString("revision")
    val forged = JSONObject().put("card",id).put("project","personal")
        .put("do",JSONObject().put("replace","forged role").put("revision",bodyRevision))
    val malformed = runCatching { policy.check(forged) }.exceptionOrNull()
    check(malformed is IllegalArgumentException && malformed.message?.startsWith("字段 project 属于 do。") == true) {
        "Forged project must be rejected by CARD argument validation: $malformed"
    }
    check(cards.list().associate { it.id to cards.resolve(it.id) } == beforeCards && cards.trashListJson() == beforeTrash)
    val edit = registry.executeWithOutcome("card", JSONObject().put("card", id)
        .put("do", JSONObject().put("replace", "forbidden").put("revision", bodyRevision)).toString())
    check(edit.errorCode == "permission" && cards.resolve(id) == before)
    val cli = WorkspaceFileToolProvider.cardCommand { args, parent -> registry.executeWithOutcome("card", args.toString(), parentDiagnostic=parent) }
    for ((action, target) in listOf("edit" to id, "create" to "QA/Forbidden", "move" to id, "delete" to id, "restore" to "missing-trash")) {
        val argv = JSONArray(listOf("card", action, target))
        if (action == "move") argv.put("--to").put("QA/Forbidden")
        val frame = JSONObject().put("argv", argv)
        if (action in setOf("edit", "create")) frame.put("input", "forbidden")
        val result = cli.execute(frame)
        check(result.errorCode == "permission") { "CLI without edit allowed $action: ${result.text}" }
        check(cards.resolve(id) == before && cards.list().size == 1)
    }
    println("PASS a grant without edit cannot mutate cards through managed tools or the Shell CLI")
}
