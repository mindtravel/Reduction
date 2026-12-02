package com.mindtravel.reduction.checks.desktopwindows.host.tools

import com.mindtravel.reduction.checks.desktopwindows.support.testAgentRuns
import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantWorkspaceReadTool
import com.mindtravel.reduction.app.desktophost.host.DesktopCardLibrary
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.LegacyOrderEvidence
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.PersonalMaterials
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDirectory
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.app.desktophost.host.openChiefOffice

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import com.mindtravel.reduction.plugin.harness.shared.SelectedPersonalCards
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/** Actual registered Assistant and authenticated phone calls against isolated production ledgers. */
object AssistantWorkspaceReadContract {
    @JvmStatic fun main(args: Array<String>) {
        val fixture = WorkspaceReadFixture(Files.createTempDirectory("assistant-workspace-read-").toFile())
        val evidence = JSONObject().put("schema", 1).put("scenarios", fixture.scenarios)
        try {
            fixture.verify()
            evidence.put("passed", true).put("observations", fixture.observations)
            println("PASS Assistant workspace reads: local and phone registrations, pending ledgers, pagination, current bindings, rejected writes and unchanged ledger state")
        } catch (failure: Throwable) {
            evidence.put("passed", false).put("failure", failure.toString())
            throw failure
        } finally {
            val report = args.firstOrNull() ?: System.getProperty("reduction.workspaceReadEvidence")
                ?: System.getenv("REDUCTION_WORKSPACE_READ_EVIDENCE")
            if (report != null) File(report).apply { parentFile?.mkdirs(); writeText(evidence.toString(2)) }
        }
    }
}

private class WorkspaceReadFixture(private val temp: File) {
    val scenarios = JSONArray()
    val observations = JSONObject()
    private fun folder(name: String) = File(temp, name).apply { mkdirs() }.canonicalFile
    private val alpha = folder("alpha")
    private val oldAlpha = folder("old-alpha")
    private val beta = folder("alpha/nested")
    private val hidden = folder("unbound")
    private val chiefRoot = folder("chief")
    private val ordersFile = File(temp, "orders.sqlite3")
    private val runsFile = File(temp, "runs.sqlite3")
    private val orders = com.mindtravel.reduction.app.desktophost.host.WorkOrders(ordersFile)
    private val tickets = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(chiefRoot)
    private val runs = testAgentRuns(runsFile)
    private val workflow = AgentWorkflow()
    private val plugins = ToolPlugins(folder("plugins"))
    private var settings = AppSettings(agentDirectories = listOf(
        AgentDirectory(alpha.path, false, projectId = "alpha"),
        AgentDirectory(beta.path, false, projectId = "beta")))
    private val cards = DesktopCardLibrary.openStore(folder("cards"))
    private val materials = PersonalMaterials(folder("materials"), SelectedPersonalCards(cards), PersonalLog(folder("log")),
        folder("replays"), MemoStore(cards),
        com.mindtravel.reduction.plugin.standard.cards.CardRepository(cards, folder("card-cache"))::cardWriteScope)
    private val office = openChiefOffice(chiefRoot, { settings }, object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("Read invoked a model")
    }, orders, materials, com.mindtravel.reduction.app.desktophost.host.LegacyOrderEvidence(runs, workflow, DesktopRuntime.company), { _, _, _ -> null }, CardSources(File(temp, "card-sources.json")), plugins, listOf(temp), { chief ->
        StaffDirectory(chief, runs, workflow, orders) { settings.agentDirectories }
    }, { _, _, _, _ -> error("Read invoked card mutation") }, platform = com.mindtravel.reduction.app.desktophost.host.DesktopRuntime.company, alphaXivKey = { "" })
    private var identity = "a".repeat(64)
    private var readHook: (() -> Unit)? = null
    private val endpoint = PhoneAssistantEndpoint(folder("phone"), { settings }, office::questionScope,
        libraryIdentity = { identity }, sourceLibraryId = { "workspace-read-library" }, assistantTools = { binding(AssistantToolExposure.PAIRED_PHONE) },
        taskView = { _, _ -> error("Assistant escaped into UI task actions") }) { _, _, _ -> error("No original in extension-only catalog") }
    private val pendingTargets = linkedSetOf<String>()
    private val pendingQuestions = linkedSetOf<String>()
    private lateinit var paused: String
    private lateinit var needsInput: String
    private lateinit var originalSettings: AppSettings

    private fun access() = AssistantWorkspaceAccess.resolve(settings, office::questionScope)
    private fun tool(query: (String) -> JSONArray = { project -> office.questions(project).also { readHook?.invoke() } }) =
        AssistantWorkspaceReadTool(access(), ::access, office.directory, query)
    private fun binding(exposure: AssistantToolExposure) = plugins.assistantTools(exposure).withWorkspaceRead(tool())
    private fun request(operation: String) = JSONObject().put("protocol", PhoneAssistantEndpoint.PROTOCOL)
        .put("operation", operation).put("credential", identity).put("turn", "workspace-read-fixture")
    private fun send(request: JSONObject, sender: String = identity) =
        endpoint.handle(sender, request, request.toString().toByteArray(Charsets.UTF_8).size)
    private fun catalog() = send(request("catalog").put("workspaceProtocol",PhoneAssistantEndpoint.WORKSPACE_PROTOCOL)).getJSONObject("value")
    private fun modelArgs(args: JSONObject) = JSONObject(args.toString()).put("summary", "读取隔离工作区待办")
    private fun remoteRequest(args: JSONObject, scope: String) = request("extension-call")
        .put("scope", scope).put("tool", "read_workspace").put("arguments", modelArgs(args))
    private fun remote(args: JSONObject, scope: String): JSONObject {
        val reply = send(remoteRequest(args, scope))
        check(!reply.has("error")) { reply.toString() }
        val value = reply.getJSONObject("value")
        check(value.getString("status") == ToolExecution.Status.SUCCEEDED.name) { value.toString() }
        return JSONObject(value.getString("text"))
    }
    private fun local(args: JSONObject, bound: AssistantToolBinding): JSONObject {
        val result = bound.registry.executeWithOutcome("read_workspace", modelArgs(args).toString())
        check(result.status == ToolExecution.Status.SUCCEEDED) { result.text }
        return JSONObject(result.text)
    }
    private fun query(view: String, project: String = "alpha", offset: Int = 0) =
        JSONObject().put("view", view).put("offset", offset).put("summary", "读取隔离工作区待办")
            .apply { if (view != "directory") put("project", project) }
    private fun trace(name: String, vararg events: String) {
        scenarios.put(JSONObject().put("name", name).put("initial", "Declared").put("trace", JSONArray(events.map {
            JSONObject().put("event", it).put("state", if (it in setOf("WR04", "WR05", "WR06")) "Rejected" else "Page")
        })))
    }
    private fun ticket(name: String, status: String, project: String = "alpha", root: File = alpha,
                       question: String = "", order: String = ""): String {
        val token = UUID.randomUUID().toString()
        val data = JSONObject().put("project", project).put("root", root.path).put("goal", name)
            .put("topic", "unknown").put("sources", JSONArray())
        if (order.isNotBlank()) data.put("orderId", order)
        val id = tickets.submit(token, token, data)
        tickets.update(id) {
            it.put("status", status).put("phase", if (status == "paused") "等用户决定" else status)
            if (question.isNotBlank()) it.put("userQuestion", question).put("questionSource", "chief")
            if (status == "done") it.put("summary", "$name delivered").put("result", "$name delivered")
        }
        return id
    }
    private fun order(id: String, stage: String = "open", root: File = alpha, project: String = "alpha", proof: Boolean = true) {
        JdbcLedger(ordersFile).transaction { sql ->
            sql.execute("INSERT INTO delivery_order VALUES(?,?,?,?,?,?,?,?)",
                id, project, id, "fixture delivery", "fixture acceptance", "unknown", stage, "1")
        }
        if (proof) orders.addEvidence(project, id, root.path, "proof-$id", "test", "$id evidence", "")
    }
    private fun question(id: String, project: String = "alpha", root: File = alpha, recipient: String = "super") {
        orders.saveQuestion(id, project, root.path, "请确认 $id。", JSONArray(listOf("保留", "调整")), recipient, "盘点隔离夹具")
    }
    private fun seed() {
        paused = ticket("old blocked chief", "paused", question = "请提供尚未提交的原始样本。")
        pendingTargets += "chief/$paused"
        val answered = ticket("answered chief", "paused", question = "已回答的选择？")
        pendingTargets += "chief/$answered"
        val answeredItem = office.questions("alpha").objects().single { it.getString("order") == answered }
        orders.markAnswered(answeredItem.getString("version"), "already answered", answeredItem.getString("text"), answeredItem.getString("text"))
        pendingTargets += "chief/" + ticket("queued chief", "queued")
        pendingTargets += "chief/" + ticket("running chief", "running")
        ticket("completed chief", "done")
        ticket("cancelled chief", "cancelled", question = "取消后不可再问。")
        needsInput = ticket("delivered but awaiting user input", "done", question = "请选择下一步要使用的实际样本。")
        pendingTargets += "chief/$needsInput"
        pendingQuestions += needsInput
        val resolved = ticket("delivered and already answered", "done", question = "已经答复的样本选择？")
        val resolvedItem = office.questions("alpha").objects().single { it.getString("order") == resolved }
        orders.markAnswered(resolvedItem.getString("version"), "sample chosen", resolvedItem.getString("text"), resolvedItem.getString("text"))
        ticket("old-root chief", "paused", root = oldAlpha, question = "旧目录问题。")
        ticket("unbound chief", "paused", project = "hidden", root = hidden, question = "不可见问题。")
        ticket("beta chief", "paused", project = "beta", root = beta, question = "Beta 问题。")
        repeat(34) { index ->
            val id = "pending-order-" + index.toString().padStart(2, '0')
            order(id)
            pendingTargets += "order/$id"
        }
        order("awaiting-acceptance", stage = "review")
        ticket("awaiting-acceptance", "done", order = "awaiting-acceptance")
        pendingTargets += "order/awaiting-acceptance"
        order("completed-order", stage = "done")
        order("old-root-order", root = oldAlpha)
        order("unbound-order", root = hidden, project = "hidden")
        order("proofless-order", proof = false)
        val currentRun = runs.add("legacy pending", "alpha", alpha.path, "legacy fixture", projectId = "alpha")
        runs.end(currentRun, AgentRuns.REVIEW, "legacy receipt")
        pendingTargets += "task/" + currentRun.number
        runs.end(runs.add("legacy stopped", "alpha", alpha.path, "cancelled", projectId = "alpha"), AgentRuns.STOPPED, "stopped")
        runs.add("mislabelled nested", "alpha", beta.path, "foreign root", projectId = "alpha")
        runs.add("legacy old root", "alpha", oldAlpha.path, "old root", projectId = "alpha")
        repeat(34) { index -> question("pending-question-$index"); pendingQuestions += "pending-question-$index" }
        question("pending-mention", recipient = "chief")
        pendingQuestions += "pending-mention"
        question("answered-question")
        orders.markAnswered("answered-question", "yes", "old", "old")
        question("archived-question")
        orders.archive(JSONObject().put("version", "archived-question").put("project", "alpha")
            .put("order", "archived-question").put("text", "archived"))
        question("old-root-question", root = oldAlpha)
        question("unbound-question", project = "hidden", root = hidden)
        orders.saveQuestion("global-question", "", "", "Global chat only", JSONArray(), "super", "")
        pendingQuestions += paused
        pendingQuestions += "awaiting-acceptance"
        originalSettings = settings
    }

    private fun allPages(view: String, call: (JSONObject) -> JSONObject): Pair<List<JSONObject>, Int> {
        val first = call(query(view))
        val total = first.getInt("total")
        val rows = mutableListOf<JSONObject>()
        var page = first
        var pages = 0
        while (true) {
            pages++
            check(page.getInt("total") == total && page.getInt("offset") == rows.size)
            val entries = page.getJSONArray("items").objects()
            check(entries.size <= 30)
            rows += entries
            if (!page.has("nextOffset")) break
            check(entries.size == 30 && page.getInt("nextOffset") == rows.size && pages <= 10)
            page = call(query(view, offset = page.getInt("nextOffset")))
        }
        check(rows.size == total)
        return rows to pages
    }
    private fun ledgerSnapshot(): JSONObject {
        val result = JSONObject()
        for (file in listOf(ordersFile, File(chiefRoot, "tickets.sqlite3"), runsFile)) {
            val tables = JdbcLedger(file).transaction { sql ->
                val names = sql.rows("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")
                JSONArray(names.map { row ->
                    val name = row.single()
                    val escaped = name.replace("\"", "\"\"")
                    val values = sql.rows("SELECT * FROM \"$escaped\"").map { JSONArray(it).toString() }.sorted()
                    JSONArray(listOf(name, JSONArray(values)))
                })
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(tables.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            result.put(file.name, JSONObject().put("sha256", digest).put("tables", tables.length()))
        }
        return result
    }
    fun verify() {
        verifyReads()
    }
    private fun verifyReads() {
        seed()
        check(access().read && !access().write)
        val before = ledgerSnapshot()
        val desktop = binding(AssistantToolExposure.LOCAL)
        check("read_workspace" in desktop.registry)
        check(desktop.registry.specs().single { it.name == "read_workspace" }.parameters.none { it.name in setOf("answer", "decision", "goal", "action") })
        check(!catalog().has("extensions"))
        check(send(remoteRequest(query("tasks"), "ungranted")).has("error"))
        trace("phone without pairing grant", "WR04")
        endpoint.authorizeLibraryPeer(identity)
        val catalog = catalog()
        val declared = catalog.getJSONArray("extensions").objects().map(ToolSpec::fromDeclaration)
            .single { it.name == "read_workspace" }
        check(declared.toResponsesJson().similar(desktop.registry.specs().single { it.name == declared.name }.toResponsesJson()))
        val required = declared.toResponsesJson().getJSONObject("parameters").getJSONArray("required")
        check((0 until required.length()).all { modelArgs(JSONObject()).has(required.getString(it)) })
        check((0 until required.length()).any { required.getString(it) == "summary" })
        val scope = catalog.getString("extensionScope")
        val directory = local(JSONObject(), desktop)
        check(directory.getInt("total") == 2)
        check(directory.similar(remote(JSONObject(), scope)))
        val alphaRow = directory.getJSONArray("items").objects().single { it.getString("project") == "alpha" }
        check(alphaRow.getInt("pendingTasks") == pendingTargets.size) { alphaRow.toString() }
        check(alphaRow.getInt("pendingQuestions") == pendingQuestions.size) { alphaRow.toString() }
        trace("local authorized read-only directory", "WR01")
        trace("phone authorized read-only directory", "WR02")

        for (view in listOf("tasks", "questions")) {
            val (localRows, localPages) = allPages(view) { local(it, desktop) }
            val (phoneRows, phonePages) = allPages(view) { remote(it, scope) }
            check(localPages > 1 && localPages == phonePages)
            check(JSONArray(localRows).similar(JSONArray(phoneRows)))
            val key = if (view == "tasks") "target" else "order"
            val expected = if (view == "tasks") pendingTargets else pendingQuestions
            val actual = localRows.map { it.getString(key) }
            check(actual.toSet() == expected) { "$view mismatch: actual=$actual expected=$expected" }
            check(actual.distinct().size == localRows.size)
            check(localRows.none { it.has("root") || it.has("path") || it.has("artifactDir") })
            val beyond = local(query(view, offset = 10000), desktop)
            check(beyond.getInt("total") == expected.size && beyond.getJSONArray("items").length() == 0 && !beyond.has("nextOffset"))
            observations.put(view, JSONObject().put("total", localRows.size).put("pages", localPages).put("items", JSONArray(localRows)))
            trace("local $view continuation", "WR01", "WR03")
            trace("phone $view continuation", "WR02", "WR03")
        }
        val firstTaskPage = local(query("tasks"), desktop).getJSONArray("items").objects()
        check(firstTaskPage.none { it.getString("target") == "chief/$paused" }) { "Question fixture must belong to a later task page" }
        val questionRows = observations.getJSONObject("questions").getJSONArray("items").objects()
        check(questionRows.single { it.getString("order") == paused }.getString("text") == "请提供尚未提交的原始样本。")
        check(questionRows.single { it.getString("order") == needsInput }.getString("text") == "请选择下一步要使用的实际样本。")
        check(questionRows.single { it.getString("order") == "pending-mention" }.getString("subject") == "mention")
        check(questionRows.single { it.getString("order") == "awaiting-acceptance" }.getString("kind") == "review")
        check(observations.getJSONObject("tasks").getJSONArray("items").objects()
            .single { it.getString("target") == "order/awaiting-acceptance" }.getString("status") == "待验收")
        check(observations.getJSONObject("tasks").getJSONArray("items").objects()
            .single { it.getString("target") == "chief/$needsInput" }.getString("status") == "待处理")

        for (bad in listOf(query("tasks", "hidden"), query("questions", "hidden"), query("tasks", ""))) {
            check(desktop.registry.executeWithOutcome("read_workspace", modelArgs(bad).toString()).status == ToolExecution.Status.FAILED)
            val remoteResult = send(remoteRequest(bad, scope))
            check(remoteResult.has("error") || remoteResult.getJSONObject("value").getString("status") == "FAILED")
        }
        trace("unbound workspace rejected", "WR04")
        for (bad in listOf(query("tasks").put("answer", "自动同意"), query("questions").put("decision", "accepted"),
            query("tasks").put("offset", -1), query("tasks").put("offset", 0.5),
            query("tasks").put("offset", "0"), JSONObject().put("view", "answer"), JSONObject().put("view", "tasks"))) {
            check(desktop.registry.executeWithOutcome("read_workspace", modelArgs(bad).toString()).status == ToolExecution.Status.FAILED)
            val remoteResult = send(remoteRequest(bad, scope))
            check(remoteResult.has("error") || remoteResult.getJSONObject("value").getString("status") == "FAILED")
        }
        trace("write fields and invalid read parameters rejected", "WR06")
        check(send(remoteRequest(query("tasks"), scope), "b".repeat(64)).has("error"))
        check(send(remoteRequest(query("tasks"), scope).put("turn", "other-turn")).has("error"))
        trace("foreign phone and changed turn rejected", "WR05")

        settings = settings.copy(agentDirectories = settings.agentDirectories.map {
            if (it.projectId == "alpha") it.copy(path = oldAlpha.path) else it
        })
        check(desktop.registry.executeWithOutcome("read_workspace", query("tasks").toString()).status == ToolExecution.Status.FAILED)
        check(send(remoteRequest(query("tasks"), scope)).has("error"))
        val movedScope = catalog().getString("extensionScope")
        check(movedScope != scope)
        val moved = remote(query("tasks"), movedScope).getJSONArray("items").objects()
        check(moved.any { it.optString("id") == "old-root-order" } && moved.none { it.optString("target") in pendingTargets })
        check(remote(query("questions"), movedScope).getJSONArray("items").objects().any { it.getString("order") == "old-root-question" })
        trace("same project rebind rejects old local and phone selections", "WR05")

        settings = originalSettings
        val readDuringRevoke = plugins.assistantTools(AssistantToolExposure.LOCAL).withWorkspaceRead(tool { project ->
            val result = office.questions(project)
            settings = settings.copy(agentDirectories = settings.agentDirectories.filterNot { it.projectId == project })
            result
        })
        check(readDuringRevoke.registry.executeWithOutcome("read_workspace", query("questions").toString()).status == ToolExecution.Status.FAILED)
        check(send(remoteRequest(query("tasks"), scope)).has("error"))
        check(local(JSONObject(), binding(AssistantToolExposure.LOCAL)).getJSONArray("items").objects().none { it.getString("project") == "alpha" })
        trace("revocation during read rejects result", "WR05")

        settings = originalSettings
        val oldPairScope = catalog().getString("extensionScope")
        endpoint.manage("revoke")
        check(send(remoteRequest(query("tasks"), oldPairScope)).has("error"))
        endpoint.authorizeLibraryPeer(identity)
        check(catalog().getString("extensionScope") != oldPairScope)
        check(send(remoteRequest(query("tasks"), oldPairScope)).has("error"))
        trace("paired phone grant generation is rechecked", "WR05")

        val currentIdentity = identity
        val identityScope = catalog().getString("extensionScope")
        readHook = { identity = "c".repeat(64) }
        try {
            val changedIdentity = send(remoteRequest(query("questions"), identityScope))
            check(changedIdentity.has("error") && !changedIdentity.has("value")) { "Old phone received a result after peer identity changed: $changedIdentity" }
        } finally {
            readHook = null
            identity = currentIdentity
        }
        trace("phone identity change during read rejects result", "WR05")

        val extra = (0 until 31).map { AgentDirectory(folder("empty-$it").path, false, projectId = "empty-" + it.toString().padStart(2, '0')) }
        settings = originalSettings.copy(agentDirectories = originalSettings.agentDirectories + extra)
        val pagedBinding = binding(AssistantToolExposure.LOCAL)
        val (directories, directoryPages) = allPages("directory") { local(it, pagedBinding) }
        check(directories.size == 33 && directoryPages == 2)
        check(directories.map { it.getString("project") }.distinct().size == 33)
        trace("directory continuation", "WR01", "WR03")
        settings = AppSettings()
        val empty = local(JSONObject(), binding(AssistantToolExposure.LOCAL))
        check(empty.getInt("total") == 0 && empty.getJSONArray("items").length() == 0)
        check(desktop.registry.executeWithOutcome("read_workspace", query("tasks").toString()).status == ToolExecution.Status.FAILED)
        trace("all workspace grants removed", "WR05")
        settings = originalSettings

        val after = ledgerSnapshot()
        check(before.similar(after)) { "Read or rejection mutated ledger contents: $before -> $after" }
        observations.put("ledgerBefore", before).put("ledgerAfter", after)
            .put("readOnlyWorkspace", true).put("declaredTool", declared.toResponsesJson())
            .put("localAndPhoneEquivalent", true).put("directoryTotal", directories.size)
            .put("directoryPages", directoryPages).put("noModelOrMutationCalls", true)
    }
}
