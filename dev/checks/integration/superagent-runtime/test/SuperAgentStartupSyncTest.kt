package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeSettingsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourcePolicySync
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** D-06: every syncable Source's policy is read once during startup, and a failing Source does not block it. */
class SuperAgentStartupSyncTest {
    @get:org.junit.Rule val folder = TemporaryFolder()

    @Test fun startupSyncsEverySyncableSourceAndRecordsFailuresWithoutBlocking() {
        SyncFixture(File(folder.root, "sync")).use { h ->
            val runtime = WorkspaceRuntime.open(WorkspaceRuntimeConfig(h.workspace, File(h.root, "runtime"), h.initial), h)
            // Hold ready before it reaches the sync step so attaching settings cannot race it.
            h.attach(runtime, RuntimeSettings(runtime, h))
            h.release.countDown()
            runtime.ready.get(8, TimeUnit.SECONDS)
            assertEquals("Ok", 1, h.okCalls.get())
            assertEquals("Bad", 1, h.badCalls.get())
            assertTrue("A failing Source is recorded, not fatal",
                h.observed.any { it.optString("type") == "policy.sync_failed" && it.optString("source") == "bad" })
            assertFalse(runtime.lifetime.isCancelled)
        }
    }

    /** Only the external applies are fixtures; Engine, SourceRegistry, Effects and the ready chain are real. */
    private class SyncFixture(val root: File) : WorkspaceRuntimeHost, RuntimeSettingsHost, AutoCloseable {
        val workspace = AssistantWorkspaceRef("sync", "binding")
        val release = CountDownLatch(1)
        val okCalls = AtomicInteger(); val badCalls = AtomicInteger()
        val observed = CopyOnWriteArrayList<JSONObject>()
        private val io = Executors.newCachedThreadPool()
        var runtime: WorkspaceRuntime? = null
        val initial = SuperAgentSettings(policy = PolicyConfig(sources = linkedMapOf(
            "ok" to SourcePolicy(extra = linkedMapOf("target" to "x")),
            "bad" to SourcePolicy(extra = linkedMapOf("target" to "y")))))

        override fun openDatabase(file: File) = JdbcSqliteDatabase(file)
        override fun configured() = true
        override fun checkWorkspace(workspace: AssistantWorkspaceRef) { require(workspace == this.workspace) }
        override fun sourceKinds(runtime: WorkspaceRuntime): List<SourceKind> {
            // hold ready until the test attaches settings, so the sync step cannot race it
            check(release.await(8, TimeUnit.SECONDS)) { "settings were not attached in time" }
            return listOf(
            SourceKind("ok", Localized("OK", "OK"), Localized("", ""), { it }, parsePolicy = { it },
                policySync = SourcePolicySync({ true }, { part, _ -> okCalls.incrementAndGet(); CompletableFuture.completedFuture(part) })),
            SourceKind("bad", Localized("Bad", "Bad"), Localized("", ""), { it }, parsePolicy = { it },
                policySync = SourcePolicySync({ true }, { _, _ ->
                    badCalls.incrementAndGet()
                    CompletableFuture<SourcePolicy>().also { it.completeExceptionally(IllegalStateException("remote policy unavailable")) }
                })))
        }
        override fun directories(runtime: WorkspaceRuntime): WorkspaceDirectories = object : WorkspaceDirectories {
            override fun exists(directory: String) = CompletableFuture.completedFuture(false)
            override fun prepare(directory: String, command: String, environment: Map<String, String>, signal: CancelSignal, timeoutMs: Long) =
                CompletableFuture.completedFuture(Unit)
        }
        override fun background(runtime: WorkspaceRuntime) = NativeWorkerBackground(runtime.sessions, null, null, runtime.control)
        override fun environment(ticket: com.mindtravel.reduction.plugin.harness.superagent.core.Ticket) = emptyMap<String, String>()
        override fun sourceLink(trigger: com.mindtravel.reduction.plugin.harness.superagent.core.Trigger) = CompletableFuture.completedFuture(emptyMap<String, String>())
        override fun readRepository(path: String, directory: Boolean, signal: CancelSignal) =
            CompletableFuture<String>().also { it.completeExceptionally(IllegalArgumentException("No repository fixture")) }
        override fun checkedImText(text: String) = text
        override fun terminalMessages(ticket: com.mindtravel.reduction.plugin.harness.superagent.core.Ticket, request: String) =
            emptyList<com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage>()
        override fun modelHost(runtime: WorkspaceRuntime) = object : NativeSessionsHost {
            override fun openModel(info: SessionInfo): ModelSession = error("This fixture never starts a model")
            override fun tools(info: SessionInfo, cancellation: CancelSignal): HarnessTools = error("No model tools")
            override fun systemPrompt(info: SessionInfo) = "Startup sync fixture"
            override fun checkActive(info: SessionInfo) {}
        }
        override fun observe(type: String, data: JSONObject) {
            if (type == "policy.sync_failed") observed.add(JSONObject(data.toString()).put("type", type))
        }
        override fun validateRoleModel(role: SessionRole, candidate: RoleModel, signal: CancelSignal) =
            CompletableFuture.completedFuture(Unit)
        override fun checkAccounts(block: String, candidate: SuperAgentSettings, signal: CancelSignal) =
            CompletableFuture.completedFuture(Unit)
        override fun blockCommands(blocked: List<String>, signal: CancelSignal) = CompletableFuture.completedFuture(Unit)
        override fun restart() {}
        override fun compareLabels(first: String, second: String) = first.compareTo(second)

        fun attach(runtime: WorkspaceRuntime, settings: RuntimeSettings) {
            this.runtime = runtime
            runtime.attachSettings(settings)
        }

        override fun close() { runtime?.close(); io.shutdownNow() }
    }
}
