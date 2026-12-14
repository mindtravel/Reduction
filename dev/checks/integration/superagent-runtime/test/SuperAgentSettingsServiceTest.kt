package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeSettingsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsConflict
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsRetryTiming
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.runtimeSettingsChangedPaths
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyVersion
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourcePolicySync
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceSetup
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.Thread as JavaThread
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Real Runtime/Engine/Store/SourceRegistry/Effects/NativeSessions; only external native checks and Source I/O are fixtures. */
class SuperAgentSettingsServiceTest {
    @get:org.junit.Rule val folder = TemporaryFolder()
    @Test fun viewAndBlocksExposeTheStoredValuesAndSeparateRevisions(): Unit = fixture().use { h ->
        val view = h.settings.view()
        assertEquals(1L, view.getLong("revision")); assertEquals(0L, view.getJSONObject("executor").getLong("revision"))
        assertEquals(h.settings.current().executor.maxWorkers, view.getJSONObject("executor").getJSONObject("value").getInt("maxWorkers"))
        assertEquals(1, view.getJSONObject("policy").getJSONObject("allowed").getInt("roster"))
        val uninstalled = h.settings.block("source:missing")
        assertFalse(uninstalled.getJSONObject("value").getBoolean("enabled"))
        assertEquals("unknownBlock", failure<UserError> { h.settings.block("source:absent") }.code)
        assertEquals("sourceNotInstalled", failure<UserError> { h.save("source:missing", mapOf("enabled" to true, "config" to emptyMap<String, Any?>())) }.code)
    }
    @Test fun noopAndInvalidBlocksRecordNoVersionOrNotice(): Unit = fixture().use { h ->
        val before = h.snapshot(); val history = h.history().size
        val unchanged = h.save("eval", h.settings.current().eval.toValue())
        assertEquals(0L, unchanged.getLong("revision")); assertFalse(unchanged.getBoolean("policy_changed")); assertFalse(unchanged.getBoolean("restarting"))
        assertEquals(before, h.snapshot()); assertEquals(history, h.history().size)
        failure<IllegalArgumentException> { h.save("executor", h.settings.current().executor.toValue() + mapOf("paused" to true)) }
        failure<SettingsConflict> { h.settings.save("eval", h.settings.current().eval.toValue(), 7, "panel", h.invocation()).get() }
        assertEquals(before, h.snapshot())
        h.trace("noop", "SS01" to "Checking", "SS03" to "Unchanged", proof = unchanged.put("unchanged", before == h.snapshot()))
        h.trace("invalid", "SS02" to "Rejected", proof = JSONObject().put("unchanged", before == h.snapshot()).put("historyCount", h.history().size))
    }
    @Test fun aChangedSavePersistsAndActuallyInjectsItsNoticeWithoutWakingAModel(): Unit = fixture().use { h ->
        val result = h.save("eval", h.settings.current().eval.copy(timeoutSeconds = 180).toValue())
        assertEquals(1L, result.getLong("revision")); assertEquals("injected", result.getString("context_delivery"))
        assertEquals(180, h.settings.current().eval.timeoutSeconds); assertEquals(2L, h.globalRevision())
        assertTrue(h.history().any { it.contains("settings_saved") && it.contains("eval.timeoutSeconds") })
        assertEquals(0, h.modelRequests.get()); assertFalse(h.runtime.effects.pending(EffectKind.notice, "settings:eval"))
        h.trace("saved", "SS01" to "Checking", "SS06" to "Committed", "SS07" to "Applied", proof = result
            .put("globalRevision", h.globalRevision()).put("history", JSONArray(h.history())))
    }
    @Test fun nonPanelOriginsCannotChangeShellOrSourceAccountFields(): Unit = fixture().use { h ->
        val before = h.snapshot()
        val executor = h.settings.current().executor
        for (origin in listOf("tool", "sync")) for (changed in listOf(executor.copy(directory = "/new"), executor.copy(prepare = "prepare"), executor.copy(blockedCommands = listOf("npm")))) {
            assertEquals("panelOnlyEnvironment", failure<UserError> { h.save("executor", changed.toValue(), origin) }.code)
        }
        for (origin in listOf("tool", "sync")) assertEquals("panelOnlyAccounts", failure<UserError> { h.save("source:roster", h.roster(account = "B"), origin) }.code)
        assertEquals(before, h.snapshot()); assertEquals(0, h.accountChecks.get()); assertTrue(h.blockedWrites.isEmpty())
        h.save("executor", executor.copy(maxWorkers = 4).toValue(), "tool")
        assertEquals(4, h.settings.current().executor.maxWorkers)
        val applied = h.save("executor", h.settings.current().executor.copy(blockedCommands = listOf("npm")).toValue())
        assertEquals(listOf(listOf("npm")), h.blockedWrites); assertTrue(applied.getBoolean("saved"))
    }
    @Test fun unknownRoleModelsFailPurePreflightWithoutPersisting(): Unit = fixture().use { h ->
        val before = h.snapshot()
        val error = failure<UserError> { h.save("eval", h.settings.current().eval.copy(model = RoleModel("missing", "model")).toValue()) }
        assertEquals("modelUnavailable", error.code); assertTrue(error.message!!.contains("not configured"))
        assertEquals(listOf(SessionRole.orchestrator), h.checkedRoles); assertEquals(before, h.snapshot()); assertEquals(0, h.modelRequests.get())
    }
    @Test fun sameBlockSaveOutrunsAnAsyncModelCheckAndKeepsTheWinner(): Unit = fixture().use { h ->
        val gate = CompletableFuture<Unit>(); h.modelGate = gate
        val slow = h.settings.save("executor", h.settings.current().executor.copy(model = RoleModel("local", "worker"), maxWorkers = 5).toValue(), 0, "panel", h.invocation())
        assertTrue(h.modelEntered.await(3, TimeUnit.SECONDS))
        h.save("executor", h.settings.current().executor.copy(maxWorkers = 2).toValue())
        val winner = h.snapshot(); gate.complete(Unit)
        failure<SettingsConflict> { slow.get(3, TimeUnit.SECONDS) }
        assertEquals(winner, h.snapshot()); assertEquals(2, h.settings.current().executor.maxWorkers); assertNull(h.settings.current().executor.model)
        h.trace("model-cas", "SS01" to "Checking", "SS04" to "Rejected", proof = JSONObject().put("unchangedAfterWinner", winner == h.snapshot()).put("maxWorkers", 2))
    }
    @Test fun accountCheckHasTheSameCasAndUnrelatedBlockChangesSurvive(): Unit = fixture().use { h ->
        val accountGate = CompletableFuture<Unit>(); h.accountsGate = accountGate
        val account = h.settings.save("source:roster", h.roster(account = "B"), 0, "panel", h.invocation())
        assertTrue(h.accountEntered.await(3, TimeUnit.SECONDS))
        h.save("source:roster", h.roster(poll = 90))
        accountGate.complete(Unit); failure<SettingsConflict> { account.get(3, TimeUnit.SECONDS) }
        assertEquals("A", h.settings.current().sources.getValue("roster").config["account"])
        assertEquals(90, (h.settings.current().sources.getValue("roster").config["pollSeconds"] as Number).toInt())
        val modelGate = CompletableFuture<Unit>(); h.modelGate = modelGate
        val pending = h.settings.save("executor", h.settings.current().executor.copy(model = RoleModel("local", "worker"), maxWorkers = 5).toValue(), h.revision("executor"), "panel", h.invocation())
        assertTrue(h.modelEntered.await(3, TimeUnit.SECONDS))
        h.settings.pause(true, "panel", h.invocation()).get(3, TimeUnit.SECONDS)
        h.save("policy", h.settings.current().policy.copy(rules = listOf(Rule("docs", "Docs", true, "Fix docs"))).toValue())
        modelGate.complete(Unit); assertTrue(pending.get(3, TimeUnit.SECONDS).getBoolean("saved"))
        assertTrue(h.settings.current().paused); assertEquals("docs", h.settings.current().policy.rules.single().id)
        assertEquals(5, h.settings.current().executor.maxWorkers); assertEquals(1L, h.revision("pause"))
    }
    @Test fun revocationAndCancellationDuringChecksCannotCommit(): Unit = fixture().use { h ->
        val gate = CompletableFuture<Unit>(); h.modelGate = gate
        val before = h.snapshot(); val signal = CancelSignal()
        val pending = h.settings.save("executor", h.settings.current().executor.copy(model = RoleModel("local", "worker")).toValue(), 0, "tool", h.invocation(signal))
        assertTrue(h.modelEntered.await(3, TimeUnit.SECONDS)); h.authorized = false; gate.complete(Unit)
        failure<SecurityException> { pending.get(3, TimeUnit.SECONDS) }; assertEquals(before, h.snapshot())
        h.authorized = true
        val cancelled = CancelSignal().apply { cancel() }
        failure<CancellationException> { h.settings.pause(true, "panel", h.invocation(cancelled)).get() }
        assertEquals(before, h.snapshot())
    }
    @Test fun policyVersionAndAffectedTicketInputsCommitTogether(): Unit = fixture(startEffects = false).use { h ->
        val ticket = h.ticket(); val before = policyVersion(h.settings.current())
        h.runtime.effects.start()
        val policy = h.settings.current().policy.copy(sources = h.settings.current().policy.sources + ("assistant" to SourcePolicy()))
        val saved = h.save("policy", policy.toValue())
        assertTrue(saved.getBoolean("policy_changed")); assertNotEquals(before, policyVersion(h.settings.current()))
        val input = h.command { h.runtime.store.tickets.get(ticket.id)!!.inputs.single { it.kind == "policy-changed" } }
        assertEquals(false, input.effect!!["requesterAllowed"])
        assertEquals(before, input.from)
        val history = h.runtime.store.settingsHistory(1).single()
        assertEquals(history.policyVersion, input.to)
        assertEquals(listOf(ticket.id), history.notified); assertEquals("policy", history.block); assertTrue(history.policyChanged)
    }
    @Test fun sqliteFailureRollsBackSettingsPolicyInputsAndNotice(): Unit = fixture(startEffects = false).use { h ->
        val ticket = h.ticket(); val before = h.snapshot(); val original = h.command { h.runtime.store.tickets.get(ticket.id)!!.toJson().toString() }
        h.command { h.runtime.store.sql { it.execute("CREATE TRIGGER deny_policy_update BEFORE UPDATE ON ticket BEGIN SELECT RAISE(ABORT,'deny policy write'); END") } }
        val policy = h.settings.current().policy.copy(sources = h.settings.current().policy.sources + ("assistant" to SourcePolicy()))
        val error = failure<Exception> { h.save("policy", policy.toValue()) }
        assertEquals(before, h.snapshot()); assertEquals(original, h.command { h.runtime.store.tickets.get(ticket.id)!!.toJson().toString() })
        assertFalse(h.runtime.effects.pending(EffectKind.notice, "settings:policy"))
        h.trace("rollback", "SS01" to "Checking", "SS05" to "Rejected", proof = JSONObject().put("error", error.message)
            .put("settingsUnchanged", before == h.snapshot()).put("ticketUnchanged", original == h.command { h.runtime.store.tickets.get(ticket.id)!!.toJson().toString() }))
    }
    @Test fun commandShimFailureIsReportedAfterItsRealSettingsCommit(): Unit = fixture().use { h ->
        h.blockFailure = true
        val failure = failure<IllegalStateException> { h.save("executor", h.settings.current().executor.copy(blockedCommands = listOf("npm")).toValue()) }
        assertTrue(failure.message!!.contains("shim unavailable")); assertEquals(listOf("npm"), h.settings.current().executor.blockedCommands)
        assertEquals(1L, h.revision("executor")); assertEquals(2L, h.globalRevision())
        h.trace("post-commit-failure", "SS01" to "Checking", "SS06" to "Committed", "SS08" to "ApplyFailed", proof = JSONObject()
            .put("error", failure.message).put("revision", h.revision("executor")).put("blocked", JSONArray(h.settings.current().executor.blockedCommands)))
    }
    @Test fun pauseWaitsForTheActualNativeNoticeInjectionAndNoopDoesNothing(): Unit = fixture().use { h ->
        val release = CountDownLatch(1); h.noticeRelease = release
        val pending = h.settings.pause(true, "panel", h.invocation())
        try {
            assertTrue(h.noticeEntered.await(3, TimeUnit.SECONDS)); assertTrue(h.settings.current().paused)
            assertFalse(pending.isDone); assertTrue(h.history().isEmpty())
        } finally { release.countDown() }
        assertTrue(pending.get(3, TimeUnit.SECONDS).getBoolean("paused")); assertEquals(1L, h.revision("pause"))
        assertTrue(h.history().any { it.contains("settings_saved") && it.contains("paused") })
        val before = h.snapshot(); val count = h.history().size
        h.settings.pause(true, "panel", h.invocation()).get(3, TimeUnit.SECONDS)
        assertEquals(before, h.snapshot()); assertEquals(count, h.history().size)
    }
    @Test fun changedSettingsWhileSetupWaitsRequestARestartWithAPendingNotice(): Unit = fixture().use { h ->
        h.setupConfigured = false
        val result = h.save("eval", h.settings.current().eval.copy(timeoutSeconds = 180).toValue())
        assertTrue(result.getBoolean("restarting")); assertEquals("pending", result.getString("context_delivery")); assertEquals(1, h.restartRequests.get())
        assertEquals(180, h.settings.current().eval.timeoutSeconds)
    }
    @Test fun syncNeedsInstalledEnabledReadyAndConfiguredSource(): Unit = fixture().use { h ->
        assertEquals(listOf("roster"), h.settings.syncable())
        assertEquals("nothingToSync", failure<UserError> { h.settings.sync("assistant", h.invocation()).get() }.code)
        h.setupConfigured = false
        assertTrue(h.settings.syncable().isEmpty()); assertEquals("nothingToSync", failure<UserError> { h.settings.sync("roster", h.invocation()).get() }.code)
        h.setupConfigured = true; h.save("source:roster", h.roster(enabled = false))
        assertTrue(h.settings.syncable().isEmpty()); assertEquals(0, h.syncCalls.get())
        h.trace("source-unavailable", "SY02" to "Rejected", proof = JSONObject().put("calls", h.syncCalls.get()).put("syncable", JSONArray(h.settings.syncable())))
    }
    @Test fun changedSourcePolicySavesOnceAndUnchangedSyncSkipsTheRevision(): Unit = fixture().use { h ->
        h.syncBehavior = { part, _ -> completed(part.copy(allowed = listOf(AllowedSender("old", "Old"), AllowedSender("new", "New")))) }
        val part = h.settings.sync("roster", h.invocation()).get(3, TimeUnit.SECONDS)
        assertEquals(2, part.allowed.size); assertEquals(1L, h.revision("policy"))
        assertEquals("ready", h.runtime.board.all.getValue("sync:roster").state)
        assertEquals("2 allowed", h.runtime.board.all.getValue("sync:roster").detail)
        val revision = h.globalRevision(); h.settings.sync("roster", h.invocation()).get(3, TimeUnit.SECONDS)
        assertEquals(revision, h.globalRevision()); assertNull(h.settings.retryWaitMillis("roster"))
        h.trace("sync", "SY01" to "Reading", "SY03" to "Synced", proof = JSONObject().put("allowed", part.allowed.size)
            .put("revision", h.revision("policy")).put("health", h.runtime.board.all.getValue("sync:roster").state))
    }
    @Test fun aPolicySaveOutrunsSourceSyncAndItsFailureSchedulesBackoff(): Unit = fixture().use { h ->
        val gate = CompletableFuture<SourcePolicy>(); h.syncBehavior = { _, _ -> gate }
        val pending = h.settings.sync("roster", h.invocation()); assertTrue(h.syncEntered.await(3, TimeUnit.SECONDS))
        h.save("policy", h.settings.current().policy.copy(rules = listOf(Rule("docs", "Docs", true, "Fix docs"))).toValue())
        gate.complete(h.part().copy(allowed = listOf(AllowedSender("late"))))
        failure<SettingsConflict> { pending.get(3, TimeUnit.SECONDS) }
        assertEquals("docs", h.settings.current().policy.rules.single().id); assertEquals(listOf("old"), h.part().allowed.map { it.id })
        assertTrue(h.runtime.board.all.getValue("sync:roster").detail.contains("Policy changed"))
        assertEquals(60_000L, h.settings.retryWaitMillis("roster"))
    }
    @Test fun failedSyncRetriesWithDoubledWaitAndSuccessClearsIt(): Unit = fixture(timing = SettingsRetryTiming(100, 400)).use { h ->
        h.syncBehavior = { part, _ -> if (h.syncCalls.get() <= 2) failed(IllegalStateException("network down")) else completed(part) }
        failure<IllegalStateException> { h.settings.sync("roster", h.invocation()).get(3, TimeUnit.SECONDS) }
        val firstWait = h.settings.retryWaitMillis("roster"); assertEquals(100L, firstWait)
        await { h.syncCalls.get() == 2 && h.settings.retryWaitMillis("roster") == 200L }
        val secondWait = h.settings.retryWaitMillis("roster")
        await { h.syncCalls.get() == 3 && h.runtime.board.all["sync:roster"]?.state == "ready" }
        assertNull(h.settings.retryWaitMillis("roster")); JavaThread.sleep(450); assertEquals(3, h.syncCalls.get())
        h.trace("retry", "SY01" to "Reading", "SY04" to "Retry", "SY06" to "Reading", "SY04" to "Retry", "SY06" to "Reading", "SY03" to "Synced", proof = JSONObject()
            .put("waits", JSONArray(listOf(firstWait, secondWait))).put("calls", h.syncCalls.get()).put("health", h.runtime.board.all.getValue("sync:roster").state))
    }
    @Test fun lifetimeEndCancelsTheScheduledRetry(): Unit = fixture(timing = SettingsRetryTiming(100, 400)).use { h ->
        h.syncBehavior = { _, _ -> failed(IllegalStateException("offline")) }
        failure<IllegalStateException> { h.settings.sync("roster", h.invocation()).get(3, TimeUnit.SECONDS) }
        assertNotNull(h.settings.retryWaitMillis("roster")); h.runtime.lifetime.cancel()
        assertNull(h.settings.retryWaitMillis("roster")); JavaThread.sleep(200); assertEquals(1, h.syncCalls.get())
        h.trace("retry-stopped", "SY01" to "Reading", "SY04" to "Retry", "SY07" to "Stopped", proof = JSONObject().put("calls", h.syncCalls.get()).put("retryCleared", h.settings.retryWaitMillis("roster") == null))
    }
    @Test fun labelsPersistAfterSuccessAndFailuresKeepTheOldMap(): Unit = fixture().use { h ->
        h.command { h.runtime.store.set("source-labels:roster", mapOf("one" to "Old")) }
        val after = linkedMapOf("one" to "Updated", "three" to "Zoo", "two" to "Alpha")
        h.labelsBehavior = { completed(after) }
        val result = h.settings.refreshLabels("roster", h.invocation()).get(3, TimeUnit.SECONDS)
        assertEquals(listOf("Alpha", "Zoo"), result.getJSONArray("added").toList())
        assertEquals(after, h.command { (h.runtime.store.get("source-labels:roster") as JSONObject).toMap() })
        h.labelsBehavior = { failed(IllegalStateException("labels offline")) }
        failure<IllegalStateException> { h.settings.refreshLabels("roster", h.invocation()).get(3, TimeUnit.SECONDS) }
        assertEquals(after, h.command { (h.runtime.store.get("source-labels:roster") as JSONObject).toMap() })
        assertEquals("noLabels", failure<UserError> { h.settings.refreshLabels("assistant", h.invocation()).get() }.code)
        h.trace("labels", "SY01" to "Reading", "SY03" to "Synced", proof = result.put("stored", JSONObject(after)))
        h.trace("labels-failed", "SY01" to "Reading", "SY05" to "Rejected", proof = JSONObject().put("storedUnchanged", true).put("stored", JSONObject(after)))
    }
    @Test fun changedPathsPreserveMissingNullArrayBoundsAndNumericKeyOrder() {
        assertEquals(listOf("0"), runtimeSettingsChangedPaths(emptyList<Any?>(), listOf(null)))
        assertEquals(listOf("0"), runtimeSettingsChangedPaths(listOf(null), emptyList<Any?>()))
        assertTrue(runtimeSettingsChangedPaths(listOf(null), listOf(null)).isEmpty())
        assertEquals(listOf("2", "10", "x"), runtimeSettingsChangedPaths(emptyMap<String, Any?>(), linkedMapOf("10" to 1, "2" to 1, "x" to 1)))
        assertEquals(20, runtimeSettingsChangedPaths(emptyList<Any?>(), (0..30).toList()).size)
    }
    @Test fun policyReceiptKeepsThePinnedRegistryOrderBeforeStorageNormalization(): Unit = fixture().use { h ->
        val policy = linkedMapOf("rules" to listOf(linkedMapOf("id" to "docs", "name" to "Docs", "enabled" to true, "instruction" to "Fix docs")),
            "sources" to linkedMapOf("roster" to linkedMapOf("allowed" to listOf(mapOf("id" to "old")), "target" to "chat")))
        h.save("policy", policy)
        // Fixed upstream SourceRegistry + settings.ts, executed against Zod 4.4.3.
        assertEquals("cd4d0e2f4d5a79159fc1d950fdef777b", h.runtime.store.settingsHistory(1).single().policyVersion)
        assertEquals("181e8f514d94913372a8bd30100d1289", policyVersion(h.settings.current()))
    }

    private fun fixture(startEffects: Boolean = true, timing: SettingsRetryTiming = SettingsRetryTiming()) = Fixture(folder.newFolder(), startEffects, timing)
    private class Fixture(root: File, startEffects: Boolean, timing: SettingsRetryTiming) : WorkspaceRuntimeHost, AutoCloseable {
        private val workspace = AssistantWorkspaceRef("settings", "binding")
        val runtime: WorkspaceRuntime
        val settings: RuntimeSettings
        @Volatile var authorized = true
        @Volatile var setupConfigured = true
        var modelGate: CompletableFuture<Unit>? = null; val modelEntered = CountDownLatch(1)
        var accountsGate: CompletableFuture<Unit>? = null; val accountEntered = CountDownLatch(1)
        val accountChecks = AtomicInteger(); val restartRequests = AtomicInteger(); val modelRequests = AtomicInteger()
        val checkedRoles = mutableListOf<SessionRole>(); val blockedWrites = mutableListOf<List<String>>()
        var blockFailure = false
        @Volatile var noticeRelease: CountDownLatch? = null; val noticeEntered = CountDownLatch(1)
        val syncCalls = AtomicInteger(); val syncEntered = CountDownLatch(1)
        var syncBehavior: (SourcePolicy, CancelSignal) -> CompletionStage<SourcePolicy> = { part, _ -> completed(part) }
        var labelsBehavior: (CancelSignal) -> CompletionStage<Map<String, String>> = { completed(emptyMap()) }
        private val settingsHost = object : RuntimeSettingsHost {
            override fun configured() = setupConfigured
            override fun validateRoleModel(role: SessionRole, candidate: RoleModel, signal: CancelSignal): CompletionStage<Unit> {
                checkedRoles.add(role); modelEntered.countDown(); signal.ensureActive()
                if (candidate.provider != "local") return failed(IllegalArgumentException("Provider not configured for this role"))
                return modelGate ?: completed(Unit)
            }
            override fun checkAccounts(block: String, candidate: SuperAgentSettings, signal: CancelSignal): CompletionStage<Unit> {
                accountChecks.incrementAndGet(); accountEntered.countDown(); signal.ensureActive(); return accountsGate ?: completed(Unit)
            }
            override fun blockCommands(blocked: List<String>, signal: CancelSignal): CompletionStage<Unit> {
                signal.ensureActive(); blockedWrites.add(blocked.toList()); return if (blockFailure) failed(IllegalStateException("shim unavailable")) else completed(Unit)
            }
            override fun restart() { restartRequests.incrementAndGet() }
            override fun compareLabels(first: String, second: String) = first.compareTo(second) // ASCII-only fixture names; no native locale claim.
        }
        init {
            val policy = PolicyConfig(rules = emptyList(), sources = linkedMapOf("assistant" to SourcePolicy(allowed = listOf(AllowedSender("person"))),
                "roster" to SourcePolicy(allowed = listOf(AllowedSender("old", "Old")), extra = linkedMapOf("target" to "chat"))))
            val initial = SuperAgentSettings(policy = policy, sources = linkedMapOf("roster" to SourceInstance(true, linkedMapOf("account" to "A", "pollSeconds" to 30)), "missing" to SourceInstance(false, emptyMap())))
            runtime = WorkspaceRuntime.open(WorkspaceRuntimeConfig(workspace, File(root, "runtime"), initial), this)
            runtime.ready.get(5, TimeUnit.SECONDS)
            runtime.sessions.ensure(SessionInfo(runtime.masterId, File(root, "runtime").canonicalPath, "Settings main", SessionRole.orchestrator)).toCompletableFuture().get(5, TimeUnit.SECONDS)
            settings = RuntimeSettings(runtime, settingsHost, timing)
            if (startEffects) runtime.effects.start()
        }
        fun invocation(signal: CancelSignal = CancelSignal()) = SettingsInvocation(signal) { if (!authorized) throw SecurityException("Invocation revoked") }
        fun save(block: String, value: Any?, origin: String = "panel") = settings.save(block, value, revision(block), origin, invocation()).get(5, TimeUnit.SECONDS)
        fun revision(block: String) = runtime.store.blockRevision(block)
        fun globalRevision() = (runtime.store.get("settings-revision") as Number).toLong()
        fun roster(account: String = "A", poll: Int = 30, enabled: Boolean = true) = linkedMapOf("enabled" to enabled, "config" to linkedMapOf("account" to account, "pollSeconds" to poll))
        fun part() = settings.current().policy.sources.getValue("roster")
        fun <T> command(action: () -> T) = runtime.command(action).get(5, TimeUnit.SECONDS)
        fun snapshot() = runtime.store.readSql { sql -> sql.query("SELECT key,value FROM kv ORDER BY key").map { it.text(0) to it.text(1) } }
        fun history() = runtime.inbox.messages(runtime.masterId, SessionBox.history).map { it.message().toString() }
        fun ticket(): Ticket {
            runtime.receive(Trigger("original", "assistant", listOf(ThreadRef("assistant", "thread")), ActorRef("assistant", "person"), true,
                "2026-12-01T00:00:00.000Z", "Original request", emptyMap(), addressed = "direct")).get(3, TimeUnit.SECONDS)
            return command { runtime.engine.evaluateDue(); val decision = runtime.engine.decide("original", Outcome.Accept("Work", "Original request", AssessmentReason.Words("explicit"), name = "work")); runtime.store.tickets.get(decision.ticketId!!)!! }
        }
        fun trace(name: String, vararg edges: Pair<String, String>, proof: JSONObject) {
            System.getProperty("settingsServiceEvidence")?.let { out -> File(out).mkdirs(); File(out, name + ".json").writeText(JSONObject().put("scenario", name)
                .put("trace", JSONArray(edges.map { (event, state) -> JSONObject().put("event", event).put("state", state).put("proof", proof) })).toString(2)) }
        }
        override fun openDatabase(file: File) = JdbcSqliteDatabase(file)
        override fun configured() = false // Keep inference/automatic dispatch out of these service tests; native notices run via real Effects.
        override fun checkWorkspace(workspace: AssistantWorkspaceRef) { require(workspace == this.workspace) }
        override fun modelHost(runtime: WorkspaceRuntime) = object : NativeSessionsHost {
            override fun openModel(info: SessionInfo): ModelSession { modelRequests.incrementAndGet(); error("No external inference in settings fixture") }
            override fun tools(info: SessionInfo, cancellation: CancelSignal): HarnessTools = error("No external inference")
            override fun systemPrompt(info: SessionInfo) = "Settings fixture"
            override fun checkActive(info: SessionInfo) { noticeRelease?.let { noticeEntered.countDown(); check(it.await(5, TimeUnit.SECONDS)) { "Notice test gate timed out" } } }
        }
        override fun sourceKinds(runtime: WorkspaceRuntime) = listOf(
            SourceKind("assistant", Localized("对话", "Chat"), Localized("", ""), { it }, scope = { _, _ -> ScopeResult(true) }),
            SourceKind("roster", Localized("名单", "Roster"), Localized("", ""), { input ->
                require(input.keys.all { it in setOf("account", "pollSeconds") }); val account = input["account"] ?: "A"; val poll = input["pollSeconds"] ?: 30
                require(account is String && poll is Number); linkedMapOf("account" to account, "pollSeconds" to poll)
            }, parsePolicy = { it }, policySync = SourcePolicySync({ (it.extra["target"] as? String)?.isNotEmpty() == true }, { part, signal ->
                syncCalls.incrementAndGet(); syncEntered.countDown(); syncBehavior(part, signal)
            }), refreshLabels = { labelsBehavior(it) }, setup = SourceSetup(listOf("account"))))
        override fun directories(runtime: WorkspaceRuntime) = object : WorkspaceDirectories {
            override fun exists(directory: String) = completed(false)
            override fun prepare(directory: String, command: String, environment: Map<String, String>, signal: CancelSignal, timeoutMs: Long): CompletionStage<Unit> = error("No automatic worker launch")
        }
        override fun background(runtime: WorkspaceRuntime) = NativeWorkerBackground(runtime.sessions, null, null, runtime.control)
        override fun environment(ticket: Ticket) = emptyMap<String, String>()
        override fun sourceLink(trigger: Trigger) = completed(emptyMap<String, String>())
        override fun readRepository(path: String, directory: Boolean, signal: CancelSignal): CompletionStage<String> = error("No external repository fixture")
        override fun checkedImText(text: String) = text
        override fun terminalMessages(ticket: Ticket, request: String) = emptyList<OutboundMessage>()
        override fun observe(type: String, data: JSONObject) {}
        override fun close() { noticeRelease?.countDown(); settings.close(); runtime.close() }
    }
    companion object {
        private fun <T> completed(value: T): CompletableFuture<T> = CompletableFuture.completedFuture(value)
        private fun <T> failed(error: Throwable): CompletableFuture<T> = CompletableFuture<T>().also { it.completeExceptionally(error) }
        private fun unwrap(error: Throwable): Throwable = if ((error is ExecutionException || error is CompletionException) && error.cause != null) unwrap(error.cause!!) else error
        private inline fun <reified T : Throwable> failure(action: () -> Unit): T {
            try { action() } catch (error: Throwable) { val cause = unwrap(error); if (cause is T) return cause; throw AssertionError("Expected " + T::class.java.name + ", got " + cause, cause) }
            throw AssertionError("Expected " + T::class.java.name)
        }
        private fun await(condition: () -> Boolean) { val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5); while (!condition()) { check(System.nanoTime() < end) { "Condition timed out" }; JavaThread.sleep(5) } }
    }
}
