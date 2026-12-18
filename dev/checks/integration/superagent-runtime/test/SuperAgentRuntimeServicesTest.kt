package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.storage.QueryTelemetry
import com.mindtravel.reduction.runtime.api.storage.writeMetric
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceFeishuRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ResourceModelCatalog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServices
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeServicesHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.preview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Execution
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketEnd
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.until
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class SuperAgentRuntimeServicesTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun actualNativeRequestsBindNewPromptsWhilePreviewAndSaveDoNotRewriteTheActiveVersion() {
        val root = folder.newFolder()
        Fixture(root).use { h ->
            val tools = h.services.tools(h.main, CancelSignal())
            val initial = h.services.prompts.current().config
            val before = h.command { h.runtime.store.keys("session-prompts:") }
            val preview = h.ok(tools, "orchestrator_prompts_save", JSONObject()
                .put("config", initial.toJson()).put("preview", true))
            assertTrue(preview.getJSONArray("previews").length() == 2)
            assertEquals(before, h.command { h.runtime.store.keys("session-prompts:") })
            val previewRef = preview.getJSONArray("previews").getJSONObject(0).getString("read")
            val page = h.ok(tools, "orchestrator_read", JSONObject().put("resource", previewRef))
            val expectedPreview = h.services.prompts.preview(initial.toValue()).orchestrator
            assertEquals(expectedPreview.take(4000), page.getString("text"))
            assertEquals(expectedPreview.length, page.getInt("total_chars"))
            h.request(h.main, "first")
            assertTrue(h.inputs.last().messages.first().content!!.contains("[dsh-superagent prompt revision 0]"))
            assertEquals(listOf(0L), h.revisions(h.main.id))
            val updated = initial.copy(communication = "New communication marker.", skills = linkedMapOf("verify-local" to "Read the actual local artifact."))
            val saved = h.services.savePrompts(updated.toValue(), 0, "panel", h.invocation()).toCompletableFuture().get(5, TimeUnit.SECONDS)
            assertEquals("injected", saved.getString("context_delivery"))
            assertEquals(1L, saved.getLong("revision"));assertEquals(1, h.inputs.size)
            assertEquals(0L, h.command { h.services.promptVersion(h.main.id).revision })
            assertFalse(tools.declarations().single { it.name == "skill" }.parameters.single().choices.orEmpty().contains("dsh-superagent-verify-local"))
            assertTrue(h.runtime.inbox.messages(h.main.id, SessionBox.history).any { it.message().toString().contains("prompt_config_saved") })
            assertFalse(h.runtime.sessions.running(h.main.id))
            h.request(h.main, "second")
            assertTrue(h.inputs.last().messages.first().content!!.contains("[dsh-superagent prompt revision 1]"))
            assertTrue(h.inputs.last().messages.first().content!!.contains("New communication marker."))
            assertEquals(listOf(0L, 1L), h.revisions(h.main.id))
            assertTrue(tools.declarations().single { it.name == "skill" }.parameters.single().choices.orEmpty().contains("dsh-superagent-verify-local"))
            assertEquals("Read the actual local artifact.", h.ok(h.services.tools(h.main, CancelSignal()), "skill",
                JSONObject().put("name", "dsh-superagent-verify-local")).getString("content"))
        }
        Fixture(root).use { reopened ->
            assertEquals(1L, reopened.command { reopened.services.promptVersion(reopened.main.id).revision })
            assertEquals(listOf(0L, 1L), reopened.revisions(reopened.main.id))
            assertTrue(reopened.command { reopened.services.mayRead(reopened.main.id, 0) })
            assertEquals(0, reopened.inputs.size)
        }
    }

    @Test fun workerReadsOnlyUsedPromptVersionsAndKeepsHostAndMandateInstructions() {
        Fixture(folder.newFolder()).use { h ->
            val worker = h.worker()
            h.request(worker, "first-worker")
            val system = h.inputs.last().messages.first().content!!
            assertTrue(system.startsWith("Repository instruction marker."))
            assertTrue(system.contains("limited proactive authorization"))
            assertTrue(system.contains("DSH_SUPERAGENT_TICKET"))
            val first = h.services.prompts.current().config
            h.services.savePrompts(first.copy(communication = "Unseen prompt").toValue(), 0, "tool", h.invocation()).toCompletableFuture().get(5, TimeUnit.SECONDS)
            val tools = h.services.tools(worker, CancelSignal())
            val blocked = h.call(tools, "orchestrator_read", JSONObject().put("resource", "prompts/1"))
            assertFalse(blocked.succeeded)
            assertEquals(0L, h.command { h.services.promptVersion(worker.id).revision })
            assertTrue(h.ok(tools, "orchestrator_read", JSONObject().put("resource", "prompts/0")).getString("text").contains("\"revision\":0"))
            h.command {
                val saved = h.runtime.store.tickets.get("ticket")!!
                h.runtime.store.tickets.save(saved.copy(ended = TicketEnd("2026-12-01T00:00:01.000Z", "human", "stopped")))
            }
            assertFalse(h.call(tools, "skill", JSONObject().put("name", "dsh-superagent-github")).succeeded)
        }
    }

    @Test fun settingsUseActualInvocationCancellationAcrossModelValidation() {
        Fixture(folder.newFolder()).use { h ->
            val signal = CancelSignal()
            val tools = h.services.tools(h.main, signal)
            val gate = CompletableFuture<Unit>()
            h.modelGate = gate
            val old = h.runtime.store.settings()
            val call = CompletableFuture.supplyAsync {
                h.call(tools, "orchestrator_settings_save", JSONObject().put("block", "eval").put("revision", 0)
                    .put("value", JSONObject(old.eval.copy(model = RoleModel("fixture", "model")).toValue())))
            }
            assertTrue(h.modelEntered.await(5, TimeUnit.SECONDS))
            signal.cancel(); gate.complete(Unit)
            assertFalse(call.get(5, TimeUnit.SECONDS).succeeded)
            assertEquals(old, h.runtime.store.settings())
            assertEquals(0L, h.runtime.store.blockRevision("eval"))
        }
    }

    @Test fun lateResourceRepliesCannotPassRevokedWorkspaceAuthority() {
        Fixture(folder.newFolder()).use { h ->
            val gate = CompletableFuture<ResourceModelCatalog>()
            h.catalogGate = gate
            val tools = h.services.tools(h.main, CancelSignal())
            val call = CompletableFuture.supplyAsync { h.call(tools, "orchestrator_read", JSONObject().put("resource", "models")) }
            assertTrue(h.catalogEntered.await(5, TimeUnit.SECONDS))
            h.authorized = false
            gate.complete(ResourceModelCatalog(null, emptyList(), emptyList()))
            assertFalse(call.get(5, TimeUnit.SECONDS).succeeded)
            assertEquals(0, h.externalCalls.get())
        }
    }

    @Test fun missingSourcesCannotCallExternalServicesAndToolSavesDoNotNotifyThemselves() {
        Fixture(folder.newFolder()).use { h ->
            val tools = h.services.tools(h.main, CancelSignal())
            assertFalse(h.call(tools, "orchestrator_read", JSONObject().put("resource", "github/issue/1")).succeeded)
            assertEquals(0, h.externalCalls.get())
            val config = h.services.prompts.current().config.copy(communication = "Tool-origin update.")
            val answer = h.ok(tools, "orchestrator_prompts_save", JSONObject().put("config", config.toJson())
                .put("preview", false).put("baseRevision", 0))
            assertEquals(1L, answer.getLong("revision"))
            assertFalse(answer.has("context_delivery"))
            assertFalse(h.runtime.inbox.messages(h.main.id, SessionBox.history).any { it.message().toString().contains("prompt_config_saved") })
            assertTrue(h.runtime.store.keys("session-prompts:").isEmpty())
            assertEquals("Tool-origin update.", h.services.prompts.version(1).config.communication)
        }
    }

    @Test fun workerScopeLocatesItsTicketBySessionWithoutDecodingEndedTickets() {
        val telemetry = QueryTelemetry()
        Fixture(folder.newFolder(), telemetry::wrap).use { h ->
            val worker = h.worker()
            val ticket = h.command { h.runtime.store.tickets.get("ticket")!! }
            var added = 0
            val results = mutableListOf<JSONObject>()
            for (ended in listOf(100, 10000)) {
                h.command {
                    h.runtime.store.atomic {
                        while (added < ended) {
                            h.runtime.store.tickets.save(ticket.copy(id = "ended-$added", title = "Ended $added",
                                ended = TicketEnd("2026-12-01T00:00:01.000Z", "human", "stopped")))
                            added++
                        }
                    }
                }
                telemetry.reset()
                val started = System.nanoTime()
                val prompt = h.services.systemPrompt(worker)
                val elapsedNs = System.nanoTime() - started
                assertTrue(prompt.contains("DSH_SUPERAGENT_TICKET"))
                val ticketStatements = telemetry.matching("FROM ticket")
                val fullListRows = ticketStatements.filter { !it.sql.contains("WHERE id=?") }.filter { it.rows >= 0 }.sumOf { it.rows }
                val ticketRows = ticketStatements.filter { it.rows >= 0 }.sumOf { it.rows }
                val metric = JSONObject().put("ended", ended).put("elapsedNs", elapsedNs)
                    .put("ticketRows", ticketRows).put("fullListRows", fullListRows)
                    .put("statements", JSONArray(ticketStatements.map {
                        JSONObject().put("sql", it.sql).put("rows", it.rows)
                    }))
                writeMetric("item4-runtime-scope-$ended", metric)
                results.add(metric)
            }
            assertEquals("scope must not decode ended tickets: $results", 0,
                results.sumOf { it.getInt("fullListRows") })
            assertEquals("only the current ticket lookup rows are read: $results",
                listOf(2, 2), results.map { it.getInt("ticketRows") })
            h.authorized = false
            assertThrows(Exception::class.java) { h.services.systemPrompt(worker) }
            h.authorized = true
            h.command {
                val current = h.runtime.store.tickets.get("ticket")!!
                h.runtime.store.tickets.save(current.copy(ended = TicketEnd("2026-12-01T00:00:01.000Z", "human", "stopped")))
            }
            assertThrows(Exception::class.java) { h.services.systemPrompt(worker) }
            assertThrows(Exception::class.java) { h.services.systemPrompt(worker.copy(id = "worker-missing")) }
        }
    }

    private class Fixture(val root: File, private val wrapDatabase: ((SqliteDatabase) -> SqliteDatabase)? = null) : WorkspaceRuntimeHost, AutoCloseable {
        val reference = AssistantWorkspaceRef("services", "binding")
        val inputs = CopyOnWriteArrayList<ModelInput>()
        @Volatile var authorized = true
        var modelGate: CompletableFuture<Unit>? = null; val modelEntered = CountDownLatch(1)
        var catalogGate: CompletableFuture<ResourceModelCatalog>? = null; val catalogEntered = CountDownLatch(1)
        val externalCalls = AtomicInteger()
        val runtime = WorkspaceRuntime.open(WorkspaceRuntimeConfig(reference, File(root, "runtime"), SuperAgentSettings()), this)
        val main: SessionInfo
        val services: RuntimeServices
        init {
            runtime.ready.get(5, TimeUnit.SECONDS)
            services = RuntimeServices(runtime, object : RuntimeServicesHost {
                override val githubLogin = ""
                override fun configured() = true
                override fun checkWorkspace() { check(authorized) { "Workspace revoked" } }
                override fun environment(ticket: Ticket?) = listOf(PromptVariable("DSH_SUPERAGENT_TICKET", ticket?.id.orEmpty(), Localized("工单", "Ticket"), "executor"))
                override fun workerSystemPrompt(info: SessionInfo) = "Repository instruction marker."
                override fun modelRetry(sessionId: String?) = emptyMap<String, Any?>()
                override fun modelCatalog(signal: CancelSignal): CompletionStage<ResourceModelCatalog> {
                    catalogEntered.countDown(); return catalogGate ?: done(ResourceModelCatalog(null, emptyList(), emptyList()))
                }
                override fun feishuPageSize() = 20
                override fun sourceLink(trigger: Trigger, signal: CancelSignal) = done(emptyMap<String, String>())
                override fun readGithub(resource: String, signal: CancelSignal): CompletionStage<Any?> { externalCalls.incrementAndGet(); error("No GitHub account") }
                override fun readFeishu(ref: ResourceFeishuRef, resource: String, pageSize: Int, signal: CancelSignal): CompletionStage<Any?> { externalCalls.incrementAndGet(); error("No Feishu account") }
                override fun readPull(number: Long, signal: CancelSignal): CompletionStage<Any> { externalCalls.incrementAndGet(); error("No GitHub account") }
                override fun claimPull(ticketId: String, pull: Any): String? = error("No GitHub account")
                override fun warn(message: String) {}
                override fun validateRoleModel(role: SessionRole, candidate: RoleModel, signal: CancelSignal): CompletionStage<Unit> {
                    modelEntered.countDown(); return modelGate ?: done(Unit)
                }
                override fun checkAccounts(block: String, candidate: SuperAgentSettings, signal: CancelSignal) = done(Unit)
                override fun blockCommands(blocked: List<String>, signal: CancelSignal): CompletionStage<Unit> = error("No shell mutation in service fixture")
                override fun restart() = error("No restart in service fixture")
                override fun compareLabels(first: String, second: String) = first.compareTo(second)
            })
            main = SessionInfo(runtime.masterId, runtime.config.stateDirectory.path, "Main", SessionRole.orchestrator)
            runtime.sessions.ensure(main).toCompletableFuture().get(5, TimeUnit.SECONDS)
            runtime.effects.start()
        }
        fun <T> command(action: () -> T): T = runtime.command(action).get(5, TimeUnit.SECONDS)
        fun invocation() = SettingsInvocation(CancelSignal()) { check(authorized) }
        fun revisions(id: String) = (runtime.store.get("session-prompts:" + id) as? JSONArray)?.let { a -> (0 until a.length()).map(a::getLong) }.orEmpty()
        fun call(tools: HarnessTools, name: String, args: JSONObject) =
            tools.execute(ToolCall("call", name, args.toString()), "execution", "request")
        fun ok(tools: HarnessTools, name: String, args: JSONObject): JSONObject {
            val result = call(tools, name, args); assertTrue(result.text, result.succeeded); return JSONObject(result.text)
        }
        fun request(info: SessionInfo, id: String) {
            runtime.sessions.prompt(info.id, id, "Inspect the current instructions", DeliveryMode.Steer).toCompletableFuture().get(5, TimeUnit.SECONDS)
            runtime.sessions.whenIdle(info.id).toCompletableFuture().get(5, TimeUnit.SECONDS)
            assertEquals("Done", runtime.sessions.lastAssistantText(info.id))
        }
        fun worker(): SessionInfo {
            val directory = File(root, "work").apply { mkdirs() }.path
            val at = "2026-12-01T00:00:00.000Z"
            val ticket = Ticket("ticket", "Work", "decision", Mandate("inferred", "version", emptyMap(), ActorRef("assistant", "person"), "module"),
                mutableListOf(), mutableListOf(Assignment("assignment", "running", at)), mutableListOf(), mutableListOf(), at, at,
                Origin("source", listOf("source")), execution = Execution("work", directory, ""))
            command { runtime.store.tickets.save(ticket) }
            return SessionInfo(workerSessionId(ticket.id), directory, "Work", SessionRole.worker).also {
                runtime.sessions.ensure(it).toCompletableFuture().get(5, TimeUnit.SECONDS)
            }
        }
        override fun openDatabase(file: File) = JdbcSqliteDatabase(file).let { db -> wrapDatabase?.invoke(db) ?: db }
        override fun configured() = false // Explicit native Session inputs; the test does not fabricate admission decisions.
        override fun checkWorkspace(workspace: AssistantWorkspaceRef) { check(workspace == reference && authorized) }
        override fun modelHost(runtime: WorkspaceRuntime) = object : NativeSessionsHost {
            override fun openModel(info: SessionInfo) = object : ModelSession {
                override val binding = ModelBinding("fixture", "native-services", "fixed")
                override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.AUTO)
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    inputs.add(input); emit(ChatStreamEvent.Content("Done")); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
                }
                override fun importContinuation(value: ModelContinuation) = error("No fixture continuation")
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() {}
            }
            override fun tools(info: SessionInfo, cancellation: CancelSignal) = services.tools(info, cancellation)
            override fun systemPrompt(info: SessionInfo) = services.systemPrompt(info)
            override fun checkActive(info: SessionInfo) { check(authorized) }
        }
        override fun sourceKinds(runtime: WorkspaceRuntime) = listOf(SourceKind("assistant", Localized("对话", "Chat"), Localized("", ""), { it }, scope = { _, _ -> ScopeResult(true) }))
        override fun directories(runtime: WorkspaceRuntime) = object : WorkspaceDirectories {
            override fun exists(directory: String) = done(false)
            override fun prepare(directory: String, command: String, environment: Map<String, String>, signal: CancelSignal, timeoutMs: Long): CompletionStage<Unit> = error("No automatic worker launch")
        }
        override fun background(runtime: WorkspaceRuntime) = NativeWorkerBackground(runtime.sessions, null, null, runtime.control)
        override fun environment(ticket: Ticket) = emptyMap<String, String>()
        override fun sourceLink(trigger: Trigger) = done(emptyMap<String, String>())
        override fun readRepository(path: String, directory: Boolean, signal: CancelSignal): CompletionStage<String> = error("No repository request")
            override fun terminalMessages(ticket: Ticket, request: String) = emptyList<OutboundMessage>()
        override fun observe(type: String, data: JSONObject) {}
        override fun close() { authorized = true; modelGate?.complete(Unit); runtime.close() }
        companion object { fun <T> done(value: T): CompletionStage<T> = CompletableFuture.completedFuture(value) }
    }
}
