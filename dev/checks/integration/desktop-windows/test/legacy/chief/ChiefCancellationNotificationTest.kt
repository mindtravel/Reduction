package com.mindtravel.reduction.checks.desktopwindows.legacy.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotificationTarget
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * W08 in docs/overview/agent-workflow.md: cancellation intent and observed return are
 * distinct facts even while the ticket remains cancelled. Against the cancellation-notification
 * subgraph in docs/plugin/harness/agent-company/management.md, these five tests target CN03
 * with both prior ACK states, CN04, CN06, and CN12 (Active -> Unknown: stop evidence
 * predates cancellation). They do not exercise CN02 (Waiting -> Unknown). Exercise the real SQLite
 * outbox and immutable reports, without a model, shell, or user's library.
 */
class ChiefCancellationNotificationTest {
    @Test fun observedStopReplacesWaitingNoticeWhenItsAcknowledgementWasLost() =
        verifyObservedStop(acknowledgeWaiting = false)

    @Test fun observedStopIsDeliveredEvenWhenWaitingNoticeWasAcknowledged() =
        verifyObservedStop(acknowledgeWaiting = true)

    private fun verifyObservedStop(acknowledgeWaiting: Boolean) = fixture(
        if (acknowledgeWaiting) "acknowledged-waiting" else "lost-ack-waiting"
    ) { f ->
        val epoch = f.claim()
        f.owner(epoch) { owner ->
            val waiting = f.store.requestCancellation(f.ticket) {}
            assertFalse("CN01/W08: requesting cancellation cannot prove an active owner stopped", waiting.getBoolean("stopped"))
            assertFalse(waiting.has("observedAt"))
            val first = f.pending().singleNotice()
            assertEquals("cancelled", first.getString("kind"))
            assertTrue(first.getString("summary").contains("尚未确认停止"))
            val originalReport = f.store.reportText(f.project, f.workspace, f.ticket, first.getString("revision"))
            f.capture("waiting")
            f.reopen()
            assertEquals("A lost ACK must replay the original immutable delivery", first.toString(), f.pending().singleNotice().toString())
            if (acknowledgeWaiting) {
                assertTrue(f.ack(first))
                assertEquals(0, f.pending().length())
                f.reopen()
                assertEquals("ACK must survive restart", 0, f.pending().length())
            }

            val returned = owner.releaseAndAwait()
            val settled = f.store.detail(f.ticket).getJSONObject("cancellation")
            assertTrue(returned.getBoolean("localExecutionEnded"))
            assertTrue(returned.getJSONObject("evidence").getBoolean("workloadStopObserved"))
            assertTrue(settled.getBoolean("stopped"))
            assertTrue(settled.getBoolean("effectKnown"))
            assertEquals("cancelled", f.store.detail(f.ticket).getString("status"))
            f.capture("observed-stop")
            val latestReport = f.latestReport()
            assertNotEquals("CN03/W08: the observed stop must publish a new immutable report", first.getString("revision"), latestReport.getString("revision"))
            assertEquals(originalReport, f.store.reportText(f.project, f.workspace, f.ticket, first.getString("revision")))

            f.reopen()
            val notices = f.pending()
            assertEquals("CN03/W08 (docs/plugin/harness/agent-company/management.md): the stopped report must enqueue one replacement after owner return; old ACK=$acknowledgeWaiting; actual=$notices", 1, notices.length())
            val stopped = notices.getJSONObject(0)
            assertNotEquals("CN03/W08 (docs/plugin/harness/agent-company/management.md): stopped=true cannot keep replaying the waiting delivery: $stopped", first.getString("id"), stopped.getString("id"))
            assertNotEquals(first.getString("revision"), stopped.getString("revision"))
            assertEquals(latestReport.getString("revision"), stopped.getString("revision"))
            assertEquals("这项工作已停止。", stopped.getString("summary"))
            assertEquals("cancelled", stopped.getString("kind"))
            assertEquals("Dispatch wake-up must follow each committed publication", 2, f.ready.size)
            assertEquals(stopped.getString("id"), f.ready.last().singleNotice().getString("id"))
            assertEquals(2L, f.count("chief_notification"))
            assertEquals(2L, f.count("chief_notification_delivery"))
            assertEquals(2, f.events("notification.published"))
            assertEquals(1, f.events("task.execution.returned"))
            assertEquals(1, f.events("cancellation.observed"))

            assertTrue("A late ACK for the old revision is still accepted", f.ack(first))
            assertEquals("CN05: a late old ACK must not consume the new delivery", stopped.getString("id"), f.pending().singleNotice().getString("id"))
            assertTrue(f.ack(stopped))
            assertEquals(0, f.pending().length())
            f.store.executionReturned(f.ticket, epoch, cleanupComplete = true)
            f.reopen()
            assertEquals("CN06: a repeated owner return cannot resurrect an acknowledged notice", 0, f.pending().length())
            assertEquals(2L, f.count("chief_notification_delivery"))
            assertEquals(2, f.ready.size)
            f.capture("acknowledged-stop")
        }
    }

    @Test fun repeatedOwnerReturnDoesNotCreateReportsEventsOrDeliveries() = fixture("duplicate-owner-return") { f ->
        val epoch = f.claim()
        f.owner(epoch) { owner ->
            f.store.requestCancellation(f.ticket) {}
            val returned = owner.releaseAndAwait()
            assertTrue(f.store.detail(f.ticket).getJSONObject("cancellation").getBoolean("stopped"))
            val first = f.pending().singleNotice()
            val counts = listOf("chief_report", "chief_notification", "chief_notification_delivery").associateWith(f::count)
            val ready = f.ready.size
            repeat(2) {
                f.reopen()
                val repeated = f.store.executionReturned(f.ticket, epoch, cleanupComplete = true)
                assertTrue("CN06: duplicate return must reuse the persisted observation", returned.similar(repeated))
                assertEquals(first.getString("id"), f.pending().singleNotice().getString("id"))
                for ((table, count) in counts) assertEquals(table, count, f.count(table))
            }
            assertTrue(f.ack(first))
            f.store.executionReturned(f.ticket, epoch, cleanupComplete = true)
            assertEquals(0, f.pending().length())
            assertEquals(ready, f.ready.size)
            assertEquals(1, f.events("task.execution.returned"))
            assertEquals(1, f.events("cancellation.observed"))
            f.capture("duplicate-return")
        }
    }

    @Test fun neverStartedCancellationPublishesOneAlreadyStoppedNotice() = fixture("never-started") { f ->
        val observation = f.store.requestCancellation(f.ticket) {}
        assertTrue(observation.getBoolean("stopped"))
        assertTrue(observation.getBoolean("effectKnown"))
        assertTrue(observation.getJSONObject("evidence").getBoolean("notStarted"))
        assertTrue(observation.getJSONObject("evidence").getBoolean("workloadStopObserved"))
        assertNull(f.store.claim(f.project))
        val first = f.pending().singleNotice()
        assertEquals("CN04: never-started work is already stopped", "这项工作已停止。", first.getString("summary"))
        f.reopen()
        assertTrue(observation.similar(f.store.requestCancellation(f.ticket) {}))
        assertEquals(first.getString("id"), f.pending().singleNotice().getString("id"))
        assertEquals(1L, f.count("chief_report"))
        assertEquals(1L, f.count("chief_notification_delivery"))
        assertEquals(1, f.events("cancellation.requested"))
        assertEquals(1, f.events("cancellation.observed"))
        assertEquals(0, f.events("task.execution.returned"))
        assertTrue(f.ack(first))
        f.store.requestCancellation(f.ticket) {}
        assertEquals(0, f.pending().length())
        f.capture("never-started")
    }

    @Test fun completedNonShellOwnerWithMissingEffectReceiptSaysResultsNeedChecking() = fixture("unknown-effect") { f ->
        val epoch = f.claim()
        val call = UUID.randomUUID().toString()
        f.store.update(f.ticket) { ticket ->
            ticket.put("nodes", JSONArray().put(JSONObject().put("id", "worker").put("actor", "staff")
                .put("status", "running").put("attempts", 1).put("title", "isolated file owner")
                .put("task", "write only inside this fixture").put("deps", JSONArray())))
        }
        val output = File(f.root, "unconfirmed-write.txt")
        // The sole worker performs a real local non-shell write and closes its call,
        // but deliberately has no business commit receipt. No remote/child owner exists.
        CompletableFuture.runAsync {
            f.store.startCall(call, f.ticket, "worker", epoch, 1, WorkspaceActor.STAFF,
                "fixture_write", "fixture-fingerprint", "", "fixture-write-$call", true)
            output.writeText("written before its operation receipt was lost")
            val context = f.log.span(f.trace, "tool.audit", JSONObject().put("ticket", f.ticket)
                .put("epoch", epoch).put("node", "worker").put("callId", call)
                .put("executionCallId", call).put("operationId", "fixture-write-$call").put("tool", "fixture_write"))
            f.store.finishCall(call, "failed", "interrupted", JSONArray(), false, context, "Operation receipt was lost")
        }.get(10, TimeUnit.SECONDS)
        assertEquals("written before its operation receipt was lost", output.readText())
        val returned = f.store.executionReturned(f.ticket, epoch, cleanupComplete = true)
        assertTrue(returned.getBoolean("localExecutionEnded"))
        assertTrue(returned.getBoolean("stopped"))
        assertFalse(returned.getBoolean("effectKnown"))
        val evidence = returned.getJSONObject("evidence")
        assertTrue(evidence.getBoolean("localExecutorStopped"))
        assertTrue(evidence.getBoolean("workloadStopObserved"))
        assertEquals(0, evidence.getJSONArray("unclosedCalls").length())
        assertEquals(call, evidence.getJSONArray("unknownEffectCalls").getString(0))
        assertEquals(1, evidence.getJSONArray("calls").length())
        assertTrue(evidence.getJSONArray("calls").getJSONObject(0).getLong("ended") > 0)
        // CN12 Active -> Unknown: observe the already-returned owner at cancellation,
        // independently of CN02 Waiting -> Unknown and the CN03 defect tested above.
        val cancelled = f.store.requestCancellation(f.ticket) {}
        assertTrue(cancelled.getBoolean("stopped"))
        assertFalse(cancelled.getBoolean("effectKnown"))
        f.reopen()
        val notice = f.pending().singleNotice()
        assertEquals("CN12: cancellation with existing stop evidence must distinguish the missing effect receipt",
            "执行已停止，已有操作的结果仍待核对。", notice.getString("summary"))
        assertFalse(notice.getString("summary").contains("尚未确认停止"))
        assertEquals(1L, f.count("chief_notification_delivery"))
        f.capture("unknown-effect")
    }

    private fun JSONArray.singleNotice(): JSONObject {
        assertEquals("Expected exactly one pending notification: $this", 1, length())
        return getJSONObject(0)
    }

    private fun fixture(label: String, body: (Fixture) -> Unit) {
        val evidenceRoot = System.getProperty("reduction.chiefCancellationEvidence")?.let(::File)
        val root = if (evidenceRoot == null) Files.createTempDirectory("chief-cancellation-$label-").toFile()
            else { evidenceRoot.mkdirs(); Files.createTempDirectory(evidenceRoot.toPath(), "$label-").toFile() }
        try {
            DiagnosticLog(File(root, "diagnostics"), "chief-cancellation-notification-test").use { log ->
                val fixture = Fixture(root, log)
                try { body(fixture) } finally { fixture.capture("final") }
            }
        } finally {
            if (evidenceRoot == null) root.deleteRecursively()
        }
    }

    private class Fixture(val root: File, val log: DiagnosticLog) {
        val project = "fixture"
        val workspace = File(root, "workspace").apply { mkdirs() }.canonicalPath
        val trace = UUID.randomUUID().toString()
        val target = ChiefNotificationTarget("desktop", "fixture-turn", trace, 1)
        private val office = File(root, "office")
        var store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(office, diagnostics = { log })
        val ready = mutableListOf<JSONArray>()
        val ticket = store.submit(trace, "isolated cancellation notification", JSONObject()
            .put("project", project).put("root", workspace).put("goal", "isolated cancellation notification")
            .put("sources", JSONArray()), target)
        init { attachCallback() }
        private fun bindings() = JSONArray().put(JSONObject().put("project", project).put("root", workspace))
        private fun attachCallback() { store.onNotificationReady = { ready.add(pending()) } }
        fun reopen() {
            store.onNotificationReady = null
            store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(office, diagnostics = { log })
            attachCallback()
        }
        fun pending() = store.pendingNotifications(target.source, bindings())
        fun ack(notice: JSONObject) = store.acknowledgeNotification(target.source, notice.getString("id"), bindings())
        fun claim(): Int {
            val claimed = requireNotNull(store.claim(project))
            assertEquals(ticket, claimed.getString("id"))
            return claimed.getInt("epoch")
        }
        fun latestReport() = store.report(project, workspace, JSONObject().put("ticket", ticket), trackReading = false)
        fun count(table: String): Long {
            require(table in setOf("chief_report", "chief_notification", "chief_notification_delivery"))
            return DriverManager.getConnection("jdbc:sqlite:" + File(office, "tickets.sqlite3").absolutePath).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM $table").use { row -> row.next(); row.getLong(1) }
                }
            }
        }
        fun events(type: String): Int {
            val events = log.readTrace(trace)
            return (0 until events.length()).count { events.getJSONObject(it).getString("eventType") == type }
        }
        fun capture(stage: String) {
            val report = runCatching { latestReport() }.getOrNull()
            File(root, "$stage.json").writeText(JSONObject().put("ticket", store.detail(ticket))
                .put("calls", store.calls(ticket)).put("pending", pending()).put("latestReport", report ?: JSONObject.NULL)
                .put("notificationCount", count("chief_notification")).put("deliveryCount", count("chief_notification_delivery"))
                .put("reportCount", count("chief_report")).put("readyCallbacks", JSONArray(ready)).toString(2))
        }
        fun owner(epoch: Int, body: (Owner) -> Unit) {
            val owner = Owner(this, epoch)
            try { body(owner) } finally { owner.releaseAndAwait() }
        }
    }

    /** One actual local owner; it starts no tool or external workload. */
    private class Owner(fixture: Fixture, epoch: Int) {
        private val ready = CountDownLatch(1)
        private val release = CountDownLatch(1)
        private val future = CompletableFuture.supplyAsync {
            ready.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            check(!fixture.store.isAttemptRunning(fixture.ticket, epoch))
            fixture.store.executionReturned(fixture.ticket, epoch, cleanupComplete = true)
        }
        init { check(ready.await(10, TimeUnit.SECONDS)) }
        fun releaseAndAwait(): JSONObject { release.countDown(); return future.get(10, TimeUnit.SECONDS) }
    }
}
