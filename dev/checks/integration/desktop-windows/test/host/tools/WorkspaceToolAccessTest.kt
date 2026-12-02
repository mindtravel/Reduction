package com.mindtravel.reduction.checks.desktopwindows.host.tools

import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole


import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.LegacyOrderEvidence
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.PersonalMaterials
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDirectory
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.app.desktophost.host.openChiefOffice

import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import com.mindtravel.reduction.plugin.harness.shared.SelectedPersonalCards
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.data.storage.RunLedgerDatabase
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.SearchGateway
import com.mindtravel.reduction.runtime.api.model.SearchResult
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Actual office.submit -> persisted actor/attempt -> production catalog/registry -> tool/effect.
 * docs/plugin/harness/tool-access.md TA01/TA03, TC02/TC10; docs/plugin/tool/search.md SE01.
 * Each scenario runs in a fresh JVM because WorkflowPolicy has process-wide installed state.
 */
class WorkspaceToolAccessTest {
    @Test fun staffCalculatorReallyExecutesAndReturnsItsDurableReceipt() = verifyCalculator("staff")

    @Test fun chiefCannotExecuteStaffCalculatorThroughTheSharedOfficeCatalog() =
        denied(probe("chief_calculator"), "chief", "calculator", "Chief cannot use the Staff calculator")

    @Test fun chiefCannotExecuteStaffSearchThroughTheSharedOfficeCatalog() =
        denied(probe("chief_search"), "chief", "web_search", "Chief cannot inherit the Staff search grant")

    @Test fun everyChiefAndStaffRoundDeclaresTheSameBusinessToolParameters() {
        val orchestration = setOf("submit_plan", "supervise_node", "submit_report", "read_material",
            "task_list", "task_read", "task_manage", "task_operation")
        val expected = setOf("calculator", "web_search", "github_repository", "shell", "read", "card",
            "arxiv_pdf", "alphaxiv_discover", "read_selected_materials", "organize_cards", "search_cards", "read_card")
        val planning = probe("planning_search")
        val stageCalls = planning.getJSONArray("calls").rows().filter { it.getString("node").startsWith("@turn/submit_plan/") }
        assertTrue(planning.toString(2), planning.getBoolean("planningLookupReturned"))
        assertEquals(1, stageCalls.size)
        assertEquals("chief", stageCalls.single().getString("actor"))
        assertEquals("ok", stageCalls.single().getString("status"))
        assertEquals("web_search", stageCalls.single().getString("tool"))
        var baseline: JSONObject? = null
        for (scenario in listOf("chief_calculator", "staff_calculator", "voice_only_search", "workspace_deny")) {
            val requests = probe(scenario).getJSONArray("requests").rows()
            assertTrue("Planning, execution and reporting must reach the actual model for $scenario", requests.size >= 3)
            for (request in requests) {
                val business = JSONObject()
                for (declaration in request.getJSONArray("declarations").rows()) {
                    val function = declaration.getJSONObject("function")
                    val name = function.getString("name")
                    if (name in orchestration) continue
                    assertFalse("Duplicate business tool $name in $scenario", business.has(name))
                    business.put(name, function.getJSONObject("parameters"))
                }
                assertTrue("$scenario missing ${expected - business.keySet()}", business.keySet().containsAll(expected))
                val previous = baseline
                if (previous == null) baseline = business
                else assertTrue("$scenario schema differs: $business expected $previous", previous.similar(business))
            }
        }
    }

    private fun verifyCalculator(actor: String) {
        val result = probe("${actor}_calculator")
        reachedNode(result, actor, "calculator")
        assertTrue(result.toString(2), result.getBoolean("declared"))
        val calls = result.getJSONArray("calls").rows().filter { it.optString("tool") == "calculator" }
        assertEquals("TC03/TC05/TC08: one production calculation, not a canned model answer: $result", 1, calls.size)
        assertEquals(result.toString(2), "ok", calls.single().getString("status"))
        assertEquals(actor, calls.single().getString("actor"))
        assertEquals(1, calls.single().getInt("attempt"))
        assertTrue("The next actual model request must contain the calculator result: $result",
            result.getJSONArray("toolReplies").rows().any { it.getString("content") == "437" })
        assertEquals("done", result.getJSONObject("ticket").getString("status"))
        assertEquals(0, result.getJSONArray("searchCalls").length())
    }

    @Test fun chiefCanUseTheConfiguredWorkspaceSearch() {
        val result = probe("chief_configured_search")
        reachedNode(result, "chief", "web_search")
        assertTrue(result.toString(), result.getBoolean("declared"))
        assertEquals(1, result.getJSONArray("searchCalls").length())
    }

    @Test fun aVoiceCredentialAloneNeverAuthorizesStaffSearch() = denied(
        probe("voice_only_search"), "staff", "web_search", "SE01: no explicit search binding; VOICE_SENTINEL must never reach SearchGateway")

    @Test fun disabledSearchRejectsARealNodeCallBeforeTheSearchPort() = denied(
        probe("search_disabled"), "staff", "web_search", "TC02/TC10: disabled search must have zero effect")

    @Test fun workspaceDeniedSearchRejectsARealNodeCallBeforeTheSearchPort() = denied(
        probe("workspace_deny"), "staff", "web_search", "TC02/TC10: workspace denyTools must have zero effect")

    private fun denied(result: JSONObject, actor: String, tool: String, contract: String) {
        reachedNode(result, actor, tool)
        val calls = result.getJSONArray("calls").rows().filter { it.optString("tool") == tool }
        val successes = calls.count { it.getString("status") == "ok" }
        val searchCalls = result.getJSONArray("searchCalls").length()
        // Both execution witnesses are checked even when an incorrect declaration already exists.
        assertTrue("$contract; declared=${result.getBoolean("declared")}, successfulCalls=$successes, searchPortCalls=$searchCalls\n${result.toString(2)}",
            result.getBoolean("declared") && successes == 0 && searchCalls == 0)
        val expected = if (result.getString("scenario") == "voice_only_search") "not_configured" else "permission"
        assertTrue("Expected $expected before any effect: $result", calls.any { it.optString("errorCode") == expected })
    }

    private fun reachedNode(result: JSONObject, actor: String, tool: String) {
        assertFalse("INFRASTRUCTURE: $result", result.has("infrastructureFailure"))
        assertEquals(result.toString(2), 1, result.getInt("planSubmissions"))
        assertTrue(result.toString(2), result.getInt("nodeRequests") > 0)
        assertEquals(tool, result.getString("requestedTool"))
        assertEquals(1, result.getInt("emittedCalls"))
        assertEquals(actor, result.getJSONObject("node").getString("actor"))
        assertEquals(1, result.getJSONObject("node").getInt("attempts"))
        assertTrue(result.toString(2), result.getJSONObject("ticket").getInt("epoch") > 0)
        for (call in result.getJSONArray("calls").rows().filter { it.optString("tool") == tool }) {
            assertEquals(actor, call.getString("actor"))
            assertEquals(result.getJSONObject("node").getString("id"), call.getString("node"))
            assertEquals(result.getJSONObject("ticket").getInt("epoch"), call.getInt("epoch"))
            assertEquals(1, call.getInt("attempt"))
            assertTrue(result.toString(2), call.getLong("ended") >= call.getLong("started"))
        }
        assertEquals(result.toString(2), result.getString("scenario") == "chief_configured_search", result.getBoolean("chiefPolicyAllows"))
        assertTrue(result.toString(2), result.getBoolean("staffPolicyAllows"))
    }

    private fun probe(scenario: String): JSONObject {
        val evidence = System.getProperty("reduction.toolAccessEvidence")?.let(::File)
        val root = if (evidence == null) Files.createTempDirectory("workspace-access-$scenario-").toFile() else
            File(evidence, "$scenario-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val java = File(System.getProperty("java.home"), if (File.separatorChar == '\\') "bin/java.exe" else "bin/java")
        val paths = linkedSetOf<String>()
        System.getProperty("java.class.path").split(File.pathSeparator).filter(String::isNotBlank).forEach(paths::add)
        var loader: ClassLoader? = javaClass.classLoader
        while (loader != null) {
            (loader as? URLClassLoader)?.urLs?.filter { it.protocol == "file" }?.forEach { paths.add(File(it.toURI()).path) }
            loader = loader.parent
        }
        paths.add(File(javaClass.protectionDomain.codeSource.location.toURI()).path)
        val output = File(root, "process.log")
        val report = File(root, "observed.json")
        val process = ProcessBuilder(java.path, "-Dfile.encoding=UTF-8", "-Duser.home=${File(root, "home").path}",
            "-Djava.io.tmpdir=${File(root, "tmp").apply { mkdirs() }.path}", "-cp", paths.joinToString(File.pathSeparator),
            WorkspaceToolAccessProbe::class.java.name, scenario, root.path).directory(root).redirectErrorStream(true).redirectOutput(output).apply {
            for ((name, child) in listOf("REDUCTION_CONFIG_DIR" to "config", "REDUCTION_DATA_DIR" to "data",
                "REDUCTION_TOOLS_DIR" to "tools", "REDUCTION_ROOT" to "workspace"))
                environment()[name] = File(root, child).apply { mkdirs() }.path
        }.start()
        try {
            assertTrue("INFRASTRUCTURE: child timed out; evidence: $root", process.waitFor(40, TimeUnit.SECONDS))
            assertTrue("INFRASTRUCTURE: missing observation: $root\n${output.readText()}", report.isFile)
            val observed = JSONObject(report.readText()).put("evidenceDirectory", root.path)
            assertEquals("INFRASTRUCTURE: ${observed.toString(2)}\n${output.readText()}", 0, process.exitValue())
            return observed
        } finally { if (process.isAlive) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) } }
    }
}

/** A process entry, never a substitute registrar or permission implementation. */
object WorkspaceToolAccessProbe {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[1]).canonicalFile
        val report = JSONObject().put("scenario", args[0]).put("contract", "tool-access TA01/TA03 TC02/TC10; search SE01")
        var exit = 0
        try { run(args[0], root, report) } catch (failure: Throwable) {
            exit = 2
            report.put("infrastructureFailure", failure.stackTraceToString())
        } finally { File(root, "observed.json").writeText(report.toString(2)) }
        exitProcess(exit)
    }

    private fun run(scenario: String, root: File, report: JSONObject) {
        fun folder(name: String) = File(root, name).apply { mkdirs() }.canonicalFile
        val actor = if (scenario.startsWith("chief_")) "chief" else "staff"
        val tool = if (scenario.endsWith("calculator")) "calculator" else "web_search"
        val config = folder("config")
        val policyFolder = File(config, "workflow").apply { mkdirs() }
        val policy = JSONObject()
        WorkflowRole.entries.forEach { policy.put(it.id, JSONArray()) }
        if (scenario in setOf("planning_search", "chief_configured_search")) policy.put("chief", JSONArray(listOf("web_search")))
        policy.put("staff", JSONArray(listOf("calculator", "web_search")))
        File(policyFolder, "tools.json").writeText(policy.toString(2))
        File(policyFolder, "workspaces.json").writeText(JSONObject().put("fixture", JSONObject()
            .put("denyTools", JSONArray(if (scenario == "workspace_deny") listOf("web_search") else emptyList<String>()))).toString(2))
        WorkflowPolicy.useConfig(config)
        report.put("chiefPolicyAllows", WorkflowPolicy.allows(WorkflowRole.CHIEF, tool))
            .put("staffPolicyAllows", WorkflowPolicy.allows(WorkflowRole.STAFF, tool)).put("requestedTool", tool)
        fun model(role: String) = RoleModelProfile("deepseek", mapOf("deepseek" to
            ModelApi("http://127.0.0.1:9", "fixture-$role", "${role.uppercase()}_MODEL_SENTINEL")))
        val workspace = folder("workspace")
        val settings = AppSettings(apiKey = "VOICE_SENTINEL", webSearchEnabled = scenario != "search_disabled",
            calculatorEnabled = true, agentDirectories = listOf(AgentDirectory(workspace.path, false, projectId = "fixture")),
            roleModels = RoleModels(model("assistant"), model("chief"), model("staff")))
        val store = PersonalStore(JdbcLedger(File(folder("personal"), "personal.sqlite3")))
        val cards = CardRepository(store, folder("card-cache"))
        val materials = PersonalMaterials(folder("materials"), SelectedPersonalCards(store), PersonalLog(folder("log")),
            folder("replays"), MemoStore(store), cards::cardWriteScope)
        val orders = com.mindtravel.reduction.app.desktophost.host.WorkOrders(File(root, "orders.sqlite3"))
        val runs = AgentRuns(RunLedgerDatabase(JdbcLedger(File(root, "runs.sqlite3"))), folder("run-events"))
        val workflow = AgentWorkflow()
        val searchCalls = CopyOnWriteArrayList<JSONObject>()
        val requests = CopyOnWriteArrayList<JSONObject>()
        val toolReplies = CopyOnWriteArrayList<JSONObject>()
        var planningLookupSent = false
        var planSubmissions = 0
        var nodeRequests = 0
        var emittedCalls = 0
        var declared = false
        val gateway = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                val names = request.tools.map { it.name }
                requests += JSONObject().put("model", request.model).put("tools", JSONArray(names))
                    .put("declarations", JSONArray(request.tools.map { it.toJson() }))
                    .put("messages", JSONArray(request.messages.map(ChatMessage::toJson)))
                fun call(name: String, body: JSONObject) {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, "fixture-call-${requests.size}", name, body.toString()))
                    onEvent(ChatStreamEvent.Finished("tool_calls")); onEvent(ChatStreamEvent.Done)
                }
                when {
                    "submit_plan" in names -> {
                        if (scenario == "planning_search") {
                            if (!planningLookupSent) {
                                planningLookupSent = true
                                call("web_search", JSONObject().put("query", "planning access").put("summary", "Read planning evidence"))
                                return
                            }
                            report.put("planningLookupReturned", request.messages.any { message ->
                                message.role == Role.TOOL && message.content.orEmpty().contains("ISOLATED_SEARCH_RECEIPT")
                            })
                        }
                        check(++planSubmissions == 1) { "Unexpected repeated planning" }
                        call("submit_plan", JSONObject().put("nodes", JSONArray().put(JSONObject()
                            .put("title", "Observe tool access").put("task", "Use the requested test tool and report the actual receipt")
                            .put("actor", actor).put("deliverables", JSONArray().put(JSONObject().put("kind", "text").put("subject", "test observation"))))))
                    }
                    "supervise_node" in names -> call("supervise_node", JSONObject().put("action", "stop")
                        .put("reason", "The isolated observation is complete; preserve actual refusal and effects"))
                    "submit_report" in names -> call("submit_report", JSONObject().put("report", "Isolated tool observation complete")
                        .put("summary", "Isolated tool observation complete"))
                    else -> {
                        nodeRequests++
                        check(nodeRequests <= 2) { "Unexpected extra node request" }
                        if (nodeRequests == 1) {
                            declared = tool in names
                            emittedCalls++
                            // Emit even if undeclared, to verify actual rejection rather than an empty list alone.
                            val arguments = JSONObject().put("summary", "Observe actual tool access")
                            if (tool == "calculator") arguments.put("expression", "19*23") else arguments.put("query", "isolated access probe")
                            call(tool, arguments)
                        } else {
                            request.messages.filter { it.role == Role.TOOL }.forEach { toolReplies += it.toJson() }
                            onEvent(ChatStreamEvent.Content("Isolated observation recorded"))
                            onEvent(ChatStreamEvent.Finished("stop")); onEvent(ChatStreamEvent.Done)
                        }
                    }
                }
            }
        }
        val search = object : SearchGateway {
            override fun search(apiKey: String, query: String, count: Int): List<SearchResult> {
                searchCalls += JSONObject().put("apiKey", apiKey).put("query", query).put("count", count)
                return listOf(SearchResult("ISOLATED_SEARCH_RECEIPT", "https://example.invalid/access-probe", "Synthetic external search response"))
            }
        }
        val plugins = object : CompanyToolPlugins {
            override val packages = CapabilityPackages(folder("plugins"))
            override fun permits(tool: String) = true
            override fun registerNativeTools(catalog: CompanyToolCatalog) = Unit
        }
        val chiefRoot = folder("chief")
        val office = openChiefOffice(chiefRoot, { settings }, gateway, orders, materials, com.mindtravel.reduction.app.desktophost.host.LegacyOrderEvidence(runs, workflow, DesktopRuntime.company),
            { _,_,_ -> if (scenario == "voice_only_search") null else com.mindtravel.reduction.plugin.tool.search.BoundWorkspaceSearchTool(
                    com.mindtravel.reduction.plugin.tool.search.WebSearchTool { query -> search.search("fixture-search-only",query) },"test"){true} }, CardSources(File(root, "card-sources.json")), plugins, listOf(root), { chief ->
                StaffDirectory(chief, runs, workflow, orders) { settings.agentDirectories }
            }, { _, _, _, _ -> error("Unexpected card tool construction") }, platform = com.mindtravel.reduction.app.desktophost.host.DesktopRuntime.company, alphaXivKey = { "" })
        val id = office.submit(JSONObject().put("request", UUID.randomUUID().toString()).put("project", "fixture")
            .put("goal", "Report the isolated tool observation").put("files", JSONArray()))
        val tickets = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(chiefRoot)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        var ticket: JSONObject
        while (true) {
            ticket = tickets.detail(id)
            if (ticket.getString("status") in setOf("done", "paused", "cancelled")) break
            check(System.nanoTime() < deadline) { "ChiefOffice did not finish: $ticket" }
            Thread.sleep(20)
        }
        report.put("ticket", ticket).put("calls", tickets.calls(id)).put("requests", JSONArray(requests))
            .put("searchCalls", JSONArray(searchCalls)).put("toolReplies", JSONArray(toolReplies))
            .put("planSubmissions", planSubmissions).put("nodeRequests", nodeRequests).put("emittedCalls", emittedCalls)
            .put("declared", declared)
        check(nodeRequests > 0 && ticket.getJSONArray("nodes").length() == 1) { "Production node not reached: $report" }
        report.put("node", ticket.getJSONArray("nodes").getJSONObject(0))
    }
}

private fun JSONArray.rows(): List<JSONObject> = (0 until length()).map(::getJSONObject)
