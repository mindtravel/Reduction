package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Execution
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.Report
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketEnd
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.LEGACY_PERSONAL_MARKERS
import com.mindtravel.reduction.plugin.standard.cards.openPersonalLibrary
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DataDirectoryMaintenanceTest {
    @get:Rule val temporary = TemporaryFolder()

    private val now = Instant.parse("2026-12-16T12:00:00Z").toEpochMilli()
    private val day = 24L * 60L * 60L * 1000L
    private val date = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault()).toString()
    private val openStores = ArrayList<PersonalStore>()

    private val leases = ArrayList<DataDirectoryLock>()

    @After fun closeStores() {
        openStores.forEach { runCatching { it.close() } }
        openStores.clear()
        leases.forEach { runCatching { it.close() } }
        leases.clear()
    }

    /** The one data-directory lease this JVM holds, like the running desktop. */
    private fun lease(root: File): DataDirectoryLock =
        leases.firstOrNull { it.directory == root } ?: DataDirectoryLock.acquire(root).also { leases += it }

    private fun write(file: File, text: String, modified: Long = now) {
        file.parentFile.mkdirs()
        file.writeText(text)
        assertTrue(file.setLastModified(modified))
    }

    private fun file(root: File, relative: String, text: String = relative, modified: Long = now): File =
        File(root, relative).also { write(it, text, modified) }

    /** Keeps the library open like the running desktop, which holds a WAL connection. */
    private fun openCardLibrary(root: File): PersonalStore =
        PersonalStore(JdbcLedger(File(root, "personal.sqlite3"))).also { openStores += it }

    private fun card(root: File, title: String): String {
        val store = openCardLibrary(root)
        val id = CardId.new()
        store.transaction { put(Card(id, title, document = "<p>$title</p>")) }
        return id.value
    }

    /** Tickets are written by the engine's own serializer, not by hand. */
    private fun ticket(
        id: String,
        directory: String?,
        ended: String?,
        report: JSONObject? = null,
        deliverables: JSONArray? = null,
    ): JSONObject {
        val assignments = ArrayList<Assignment>()
        if (report != null) {
            assignments += Assignment("assignment-$id", "ended", Instant.ofEpochMilli(now - 20 * day).toString(),
                report = Report(report.getString("state"), report.getString("summary"), report.getString("at")))
        }
        return Ticket(
            id = id, title = id, decisionId = "decision-$id",
            mandate = Mandate("task", "1", emptyMap(), ActorRef("desktop", "person"), "card"),
            channels = mutableListOf(), assignments = assignments, inputs = mutableListOf(), undelivered = mutableListOf(),
            createdAt = Instant.ofEpochMilli(now - 20 * day).toString(),
            updatedAt = Instant.ofEpochMilli(now - 10 * day).toString(),
            origin = Origin("t", emptyList()),
            ended = ended?.let { TicketEnd(it, "executor", "completed") },
            execution = directory?.let { Execution("name", it, "a") },
        ).toJson()
    }

    private fun orchestrator(root: File, tickets: List<JSONObject>, deliverables: Map<String, JSONArray>) {
        val database = File(root, "native-runtime/superagent-beta/orchestrator.sqlite3")
        database.parentFile.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:" + database.absolutePath).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA journal_mode=WAL")
                statement.execute("CREATE TABLE IF NOT EXISTS kv(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                statement.execute("CREATE TABLE IF NOT EXISTS ticket(id TEXT PRIMARY KEY, value TEXT NOT NULL, open INTEGER)")
            }
            connection.prepareStatement("INSERT OR REPLACE INTO ticket(id,value,open) VALUES(?,?,NULL)").use { insert ->
                for (ticket in tickets) {
                    insert.setString(1, ticket.getString("id"))
                    insert.setString(2, ticket.toString())
                    insert.executeUpdate()
                }
            }
            connection.prepareStatement("INSERT OR REPLACE INTO kv(key,value) VALUES(?,?)").use { insert ->
                for ((key, value) in deliverables) {
                    insert.setString(1, key)
                    insert.setString(2, value.toString())
                    insert.executeUpdate()
                }
            }
        }
    }

    private fun receiptLines(root: File): List<JSONObject> =
        File(root, ".data-maintenance/receipts.jsonl").readLines().filter(String::isNotBlank).map(::JSONObject)

    private fun actions(receipt: JSONObject): Map<String, JSONObject> =
        receipt.getJSONArray("actions").let { array -> (0 until array.length()).associate { array.getJSONObject(it).getString("class") to array.getJSONObject(it) } }

    private fun skipped(receipt: JSONObject): Set<String> =
        receipt.getJSONArray("skipped").let { array -> (0 until array.length()).map { array.getJSONObject(it).let { row -> row.getString("class") + ":" + row.getString("reason") } }.toSet() }

    /** The real flag the host sets after a completed open; tests never fake it from the files. */
    private fun opened(root: File): () -> Boolean = LibraryHealth().also { it.confirmOpened(root) }.let { health -> { health.isOpen } }

    private fun batch(root: File, date: String, movedAt: Long, content: String = "old") {
        file(root, "retired/$date/.batch.json", JSONObject().put("schema", 1).put("movedAt", movedAt).toString())
        file(root, "retired/$date/legacy/$content.txt", content, movedAt)
    }

    @Test fun defaultsAndDocumentedManifestAreOneTable() {
        val defaults = DataDirectoryManifest.defaults
        assertEquals(30, defaults.legacyRetiredDays)
        assertEquals(2, defaults.migrationKeepCount)
        assertEquals(14, defaults.migrationMinDays)
        assertEquals(30, defaults.retiredPurgeDays)
        assertEquals(5, defaults.retiredPurgeRunDays)
        assertEquals(1000, defaults.retiredRunDayMemory)
        assertEquals(14, defaults.diagnosticsMaxDays)
        assertEquals(500L * 1024 * 1024, defaults.diagnosticsMaxBytes)
        assertEquals(7, defaults.taskWorkDays)
        assertEquals(500, defaults.diagnosticEntryBudget)
        val document = File(repoRoot(), "docs/data/storage/data-directory.md").readText()
        for (entry in DataDirectoryManifest.entries) {
            if (entry.policy == DataDirectoryPolicy.UNKNOWN) continue
            for (path in entry.paths) assertTrue("documented manifest is missing $path", document.contains(path))
        }
        for (value in listOf("30 天", "2 份", "14 天", "500 MB", "7 天", "5 个不同运行日")) {
            assertTrue("documented defaults are missing $value", document.contains(value))
        }
    }

    @Test fun manifestNeverCleansPathsTheEmptyLibraryGuardReads() {
        for (marker in LEGACY_PERSONAL_MARKERS) {
            val entry = DataDirectoryManifest.entries.first { entry -> entry.paths.any { it.trimEnd('/') == marker } }
            assertEquals("$marker must stay protected", DataDirectoryPolicy.KEEP, entry.policy)
            assertTrue("$marker retention must say it is protected", entry.retention.contains("受保护"))
        }
    }

    private fun fullFixture(root: File, clock: Long = now, policy: DataDirectoryMaintenancePolicy = DataDirectoryManifest.defaults): Pair<String, DataDirectoryMaintenance> {
        val cardId = card(root, "交付卡")
        val workRoot = File(root, "native-runtime/superagent-beta/work")
        val eligible = File(workRoot, "done-one-111111111111").apply { mkdirs() }.also { write(File(it, "draft.txt"), "draft") }
        val undelivered = File(workRoot, "todo-two-222222222222").apply { mkdirs() }.also { write(File(it, "draft.txt"), "todo") }
        val recent = File(workRoot, "recent-three-333333333333").apply { mkdirs() }.also { write(File(it, "draft.txt"), "recent") }
        val active = File(workRoot, "active-four-444444444444").apply { mkdirs() }.also { write(File(it, "draft.txt"), "active") }
        val unknown = File(workRoot, "ticket-unknown").apply { mkdirs() }.also { write(File(it, "draft.txt"), "unknown") }
        val outside = temporary.newFolder("outside-work").also { write(File(it, "secret.txt"), "outside-secret") }
        val reportAt = Instant.ofEpochMilli(now - 11 * day).toString()
        val delivered = JSONArray().put(JSONObject().put("kind", "card").put("name", "交付卡").put("cardId", cardId))
        orchestrator(root, listOf(
            ticket("ticket-eligible", eligible.absolutePath, Instant.ofEpochMilli(now - 10 * day).toString(),
                JSONObject().put("state", "ready").put("summary", "ok").put("at", reportAt), delivered),
            ticket("ticket-undelivered", undelivered.absolutePath, Instant.ofEpochMilli(now - 10 * day).toString(),
                JSONObject().put("state", "ready").put("summary", "no card").put("at", reportAt)),
            ticket("ticket-recent", recent.absolutePath, Instant.ofEpochMilli(now - 2 * day).toString(),
                JSONObject().put("state", "ready").put("summary", "ok").put("at", reportAt), delivered),
            ticket("ticket-active", active.absolutePath, null),
            ticket("ticket-outside", outside.absolutePath, Instant.ofEpochMilli(now - 10 * day).toString(),
                JSONObject().put("state", "ready").put("summary", "ok").put("at", reportAt), delivered),
        ), mapOf(
            "report-deliverables:ticket-eligible:$reportAt" to delivered,
            "report-deliverables:ticket-recent:$reportAt" to delivered,
            "report-deliverables:ticket-outside:$reportAt" to delivered,
        ))

        // Legacy files and directories; chat/personal markers stay protected.
        file(root, "agent-runs.json", "legacy-agent")
        write(File(root, "agent-runs.json.events/one.jsonl"), "legacy-event")
        file(root, "agent-workflow.json", "legacy-workflow")
        file(root, "chat_history.json", "legacy-chat")
        file(root, "chat_history.json.context", "active-context")
        write(File(root, "cards/old.md"), "old-card")
        file(root, "memos.json", "old-memos")
        file(root, "appearance.json", "old-appearance")
        write(File(root, "backup-before-personal/memos.json"), "backup-memos")
        file(root, "harness.sqlite3", "old-ledger")
        write(File(root, "review-recordings/a.wav"), "old-recording")
        file(root, "review-question.json", "old-question")

        // Migration backups: three old in one class, recent third copy in another class.
        file(root, "personal.sqlite3.before-1-a", "old-a", now - 40 * day)
        file(root, "personal.sqlite3.before-2-b", "old-b", now - 30 * day)
        file(root, "personal.sqlite3.before-3-c", "old-c", now - 20 * day)
        file(root, "settings.json.before-1-a", "keep-a", now - 40 * day)
        file(root, "settings.json.before-2-b", "keep-b", now - 30 * day)
        file(root, "settings.json.before-3-c", "fresh-c", now - 2 * day)
        // Not ours: only the two exact migration prefixes above are recognized.
        file(root, "notes.before-2026.txt", "user-notes", now - 40 * day)
        write(File(root, "随便.before-x/keep.txt"), "user-folder", now - 40 * day)

        // Diagnostics v1 is read-only; v2 has an expired trace, its evidence, a recent trace and an active trace.
        file(root, "diagnostics/v1/manifest.json", "{\"schemaVersion\":1}")
        write(File(root, "diagnostics/v1/traces/legacy.jsonl"), "legacy-trace")
        val oldHash = "a".repeat(64)
        val recentHash = "b".repeat(64)
        val activeHash = "c".repeat(64)
        write(File(root, "diagnostics/v2/traces/old-trace/0000000000000001-seg.jsonl"), "expired", now - 20 * day)
        write(File(root, "diagnostics/v2/evidence/aa/$oldHash"), "old-evidence", now - 20 * day)
        write(File(root, "diagnostics/v2/traces/recent-trace/0000000000000001-seg.jsonl"), "recent", now - 1 * day)
        write(File(root, "diagnostics/v2/evidence/bb/$recentHash"), "recent-evidence", now - 1 * day)
        write(File(root, "diagnostics/v2/traces/active-trace/0000000000000001-seg.jsonl"), "active", now - 30 * day)
        write(File(root, "diagnostics/v2/evidence/cc/$activeHash"), "active-evidence", now - 30 * day)
        // Evidence recorded since it moved into its trace's folder rolls with that trace.
        write(File(root, "diagnostics/v2/traces/old-trace/evidence/dd/${"d".repeat(64)}"), "old-trace-evidence", now - 20 * day)
        write(File(root, "diagnostics/v2/traces/active-trace/evidence/ee/${"e".repeat(64)}"), "active-trace-evidence", now - 30 * day)

        // Exports, unknown files and pre-existing retired batches.
        file(root, "exports/user-report.pdf", "user-result")
        file(root, "unknown-note.txt", "unknown-content")
        batch(root, "2020-01-01", now - 3000 * day, "ancient")

        val maintenance = DataDirectoryMaintenance(root, policy, clock = { clock },
            activeTraceIds = { setOf("active-trace") }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() })
        return cardId to maintenance
    }

    @Test fun rulesMoveEachClassAndFirstRunNeverDeletes() {
        val root = temporary.newFolder("data")
        val (cardId, maintenance) = fullFixture(root)
        val first = maintenance.cleanup()
        assertTrue(first.getBoolean("firstRun"))
        assertEquals("done", first.getString("status"))

        // Legacy entries move; the empty-library guard's markers and current files stay.
        assertFalse(File(root, "agent-runs.json").exists())
        assertFalse(File(root, "agent-runs.json.events").exists())
        assertFalse(File(root, "harness.sqlite3").exists())
        assertEquals("old-card", File(root, "cards/old.md").readText())
        assertEquals("legacy-chat", File(root, "chat_history.json").readText())
        assertEquals("old-memos", File(root, "memos.json").readText())
        assertEquals("old-appearance", File(root, "appearance.json").readText())
        assertEquals("backup-memos", File(root, "backup-before-personal/memos.json").readText())
        assertEquals("active-context", File(root, "chat_history.json.context").readText())
        assertEquals("legacy-agent", File(root, "retired/$date/legacy/agent-runs.json").readText())
        assertTrue(File(root, "retired/$date/legacy/agent-runs.json.events/one.jsonl").isFile)

        // Migration backups: newest two and fresh kept; oldest moved.
        assertTrue(File(root, "personal.sqlite3.before-2-b").isFile)
        assertTrue(File(root, "personal.sqlite3.before-3-c").isFile)
        assertFalse(File(root, "personal.sqlite3.before-1-a").exists())
        assertEquals("old-a", File(root, "retired/$date/migration-backup/personal.sqlite3.before-1-a").readText())
        assertFalse(File(root, "settings.json.before-1-a").exists())
        assertEquals("keep-a", File(root, "retired/$date/migration-backup/settings.json.before-1-a").readText())
        assertTrue(File(root, "settings.json.before-2-b").isFile)
        assertTrue(File(root, "settings.json.before-3-c").isFile)
        // Only exact migration prefixes match; other `.before-` root entries stay where they are.
        assertEquals("user-notes", File(root, "notes.before-2026.txt").readText())
        assertEquals("user-folder", File(root, "随便.before-x/keep.txt").readText())
        assertFalse(File(root, "retired/$date/migration-backup/notes.before-2026.txt").exists())
        assertFalse(File(root, "retired/$date/migration-backup/随便.before-x").exists())

        // Diagnostics: expired trace moves; evidence, recent, active and v1 stay.
        assertFalse(File(root, "diagnostics/v2/traces/old-trace").exists())
        assertTrue(File(root, "retired/$date/diagnostics-trace/old-trace").isDirectory)
        assertEquals("old-trace-evidence", File(root, "retired/$date/diagnostics-trace/old-trace/evidence/dd/${"d".repeat(64)}").readText())
        assertTrue(File(root, "diagnostics/v2/traces/active-trace/evidence/ee/${"e".repeat(64)}").isFile)
        assertTrue(File(root, "diagnostics/v2/evidence/aa/${"a".repeat(64)}").isFile)
        assertTrue(File(root, "diagnostics/v2/traces/recent-trace").isDirectory)
        assertTrue(File(root, "diagnostics/v2/traces/active-trace").isDirectory)
        assertTrue(File(root, "diagnostics/v1/traces/legacy.jsonl").isFile)

        // Task work: only the ended old delivered-card directory moves; retained categories are listed.
        assertFalse(File(root, "native-runtime/superagent-beta/work/done-one-111111111111").exists())
        assertTrue(File(root, "retired/$date/task-work/done-one-111111111111/draft.txt").isFile)
        assertTrue(File(root, "native-runtime/superagent-beta/work/todo-two-222222222222/draft.txt").isFile)
        assertTrue(File(root, "native-runtime/superagent-beta/work/recent-three-333333333333/draft.txt").isFile)
        assertTrue(File(root, "native-runtime/superagent-beta/work/active-four-444444444444/draft.txt").isFile)
        assertTrue(File(root, "native-runtime/superagent-beta/work/ticket-unknown/draft.txt").isFile)
        val retained = first.getJSONArray("retainedWork").let { array -> (0 until array.length()).associate { array.getJSONObject(it).getString("name") to array.getJSONObject(it).getString("reason") } }
        assertEquals("undelivered", retained["todo-two-222222222222"])
        assertEquals("recent", retained["recent-three-333333333333"])
        assertEquals("active", retained["active-four-444444444444"])
        assertEquals("unknown", retained["ticket-unknown"])
        assertNotNull(cardId)

        // User exports, unknown files and pre-existing retired batches are untouched on the first run.
        assertEquals("user-result", File(root, "exports/user-report.pdf").readText())
        assertEquals("unknown-content", File(root, "unknown-note.txt").readText())
        assertEquals("ancient", File(root, "retired/2020-01-01/legacy/ancient.txt").readText())

        val receipt = receiptLines(root).single()
        val moved = actions(receipt)
        assertEquals(6, moved.getValue("legacy").getInt("count"))
        assertEquals(2, moved.getValue("migration-backup").getInt("count"))
        assertEquals(1, moved.getValue("diagnostics-trace").getInt("count"))
        assertEquals(1, moved.getValue("task-work").getInt("count"))
        assertFalse(receipt.toString().contains("legacy-agent"))
        assertFalse(receipt.toString().contains("old-trace"))
        assertFalse(receipt.toString().contains("unknown-note"))
        assertTrue(skipped(receipt).any { it == "diagnostics-trace:active" })
        assertTrue(File(root, ".data-maintenance/state.json").isFile)
        val usage = maintenance.usage()
        assertTrue(usage.getJSONObject("usage").getLong("exports") > 0)
        assertTrue(usage.getJSONObject("usage").getLong("retired") > 0)
        assertTrue(usage.getLong("lastCleanupAt") == now)

        // This first run's batch needs 30 calendar days plus five later run days. The pre-existing
        // 2020 batch is already past the calendar bar, so five real run days release it; today's
        // batch still waits for day 30.
        for (offset in 1..29) {
            DataDirectoryMaintenance(root, clock = { now + offset * day }, activeTraceIds = { setOf("active-trace") },
                libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
            assertTrue("today's batch stayed after $offset later runs", File(root, "retired/$date").isDirectory)
            if (offset == 3) assertTrue("four run days are not five", File(root, "retired/2020-01-01").isDirectory)
            if (offset == 4) assertFalse(File(root, "retired/2020-01-01").exists())
        }
        val matured = DataDirectoryMaintenance(root, clock = { now + 30 * day }, activeTraceIds = { setOf("active-trace") },
            libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertFalse(matured.getBoolean("firstRun"))
        // Only today's batch is left to release; the ancient one went on its fifth run day.
        assertEquals(1, actions(matured).getValue("retired").getInt("count"))
        assertFalse(File(root, "retired/$date").exists())
        assertEquals("user-result", File(root, "exports/user-report.pdf").readText())
        assertEquals(31, receiptLines(root).size)
    }

    @Test fun unhealthyLibraryBlocksEveryCleanupAndKeepsTheEmptyLibraryGuard() {
        for (empty in listOf(false, true)) {
            val root = temporary.newFolder("guard-$empty")
            if (empty) file(root, "personal.sqlite3", "")
            file(root, "agent-runs.json", "legacy-agent")
            file(root, "chat_history.json", "legacy-chat")
            file(root, "memos.json", "old-memos")
            file(root, "backup-before-personal/memos.json", "backup")
            val result = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
            assertEquals("library_unhealthy", result.getString("status"))
            assertEquals("legacy-agent", File(root, "agent-runs.json").readText())
            assertEquals("legacy-chat", File(root, "chat_history.json").readText())
            assertEquals("backup", File(root, "backup-before-personal/memos.json").readText())
            assertFalse(File(root, ".data-maintenance").exists())
            assertTrue(File(root, "retired").let { !it.exists() || it.list().isNullOrEmpty() })
            assertThrows(IllegalStateException::class.java) { openPersonalLibrary(root) { error("must not connect") } }
        }
        val recovering = temporary.newFolder("guard-recovery")
        card(recovering, "已有卡片")
        File(recovering, "personal-library-recovery/session").mkdirs()
        file(recovering, "agent-runs.json", "legacy-agent")
        assertEquals("library_unhealthy",
            DataDirectoryMaintenance(recovering, clock = { now }, libraryOpened = opened(recovering), lease = lease(recovering), unfinishedTraceIds = { emptySet() }).cleanup().getString("status"))
        assertEquals("legacy-agent", File(recovering, "agent-runs.json").readText())
    }

    @Test fun aPersistentlyWrongClockCannotPurgeABatchWithinAFewRuns() {
        val root = temporary.newFolder("clock")
        card(root, "卡片")
        file(root, "agent-runs.json", "one")
        DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(File(root, "retired/$date/.batch.json").isFile)
        // The clock is wrong from then on and jumps 40 days. Even though the calendar check passes,
        // each launch is only one run day; four later run days are not the five deletion needs.
        for (offset in 40L..43L) {
            val wrong = DataDirectoryMaintenance(root, clock = { now + offset * day }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
            assertTrue("batch stayed after ${offset - 39} later run days", File(root, "retired/$date/legacy/agent-runs.json").isFile)
            assertFalse(actions(wrong).containsKey("retired"))
        }
        val fifth = DataDirectoryMaintenance(root, clock = { now + 44 * day }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals(1, actions(fifth).getValue("retired").getInt("count"))
        assertFalse(File(root, "retired/$date").exists())
    }

    @Test fun aTwiceAWeekUserReleasesTheBatchAroundThirtyDays() {
        val root = temporary.newFolder("twice-week")
        card(root, "卡片")
        file(root, "agent-runs.json", "one")
        DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        // Two starts a week: day 4, 7, 11, 14, 18, 21, 25, 28, then 30. The calendar bar is the
        // last one to clear.
        for (offset in listOf(4L, 7L, 11L, 14L, 18L, 21L, 25L, 28L)) {
            val result = DataDirectoryMaintenance(root, clock = { now + offset * day }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
            assertTrue("batch stayed on day $offset", File(root, "retired/$date").isDirectory)
            assertFalse(actions(result).containsKey("retired"))
        }
        val released = DataDirectoryMaintenance(root, clock = { now + 30 * day }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals(1, actions(released).getValue("retired").getInt("count"))
        assertFalse(File(root, "retired/$date").exists())
    }

    @Test fun aMonthlyUserReleasesTheBatchAfterFiveMonths() {
        val root = temporary.newFolder("monthly")
        card(root, "卡片")
        file(root, "agent-runs.json", "one")
        DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        // One start a month: the calendar passes at day 30, but only the fifth later run day
        // (day 150) supplies the five distinct run days.
        for (month in 1L..4L) {
            val result = DataDirectoryMaintenance(root, clock = { now + month * 30 * day }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
            assertTrue("batch stayed after month $month", File(root, "retired/$date").isDirectory)
            assertFalse(actions(result).containsKey("retired"))
        }
        val fifthMonth = DataDirectoryMaintenance(root, clock = { now + 150 * day }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals(1, actions(fifthMonth).getValue("retired").getInt("count"))
        assertFalse(File(root, "retired/$date").exists())
    }

    @Test fun aClockBehindTheLastRecordedRunPurgesNothing() {
        val root = temporary.newFolder("clock-back")
        card(root, "卡片")
        val movedAt = now
        batch(root, date, movedAt)
        val movedDay = LocalDate.ofInstant(Instant.ofEpochMilli(movedAt), ZoneId.systemDefault())
        // Five run days after the move and a last run far ahead: only the backward clock check
        // stands between this batch and deletion.
        val days = JSONArray((1L..5L).map { movedDay.plusDays(it).toString() })
        file(root, ".data-maintenance/state.json", JSONObject()
            .put("schema", 1).put("initialized", true)
            .put("lastCleanupAt", movedAt + 100 * day)
            .put("runCount", 6)
            .put("runDays", days).toString())
        val behind = DataDirectoryMaintenance(root, clock = { movedAt + 40 * day }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(File(root, "retired/$date/legacy/old.txt").isFile)
        assertFalse(actions(behind).containsKey("retired"))
        assertTrue(skipped(behind).contains("retired:clock_backwards"))
    }

    @Test fun retiredFoldersWithoutOurReceiptAreNeverDeleted() {
        val root = temporary.newFolder("foreign-retired")
        card(root, "卡片")
        write(File(root, "retired/2020-01-01/legacy/ancient.txt"), "ancient", now - 3000 * day)
        DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        val second = DataDirectoryMaintenance(root, clock = { now + day }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals("ancient", File(root, "retired/2020-01-01/legacy/ancient.txt").readText())
        assertTrue(skipped(second).contains("retired:no_receipt"))
    }

    @Test fun safetyBoundariesProtectOutsideSymlinkAndLockedFiles() {
        val root = temporary.newFolder("boundary")
        card(root, "卡片")
        for (dayOffset in 0..2) file(root, "personal.sqlite3.before-locked-$dayOffset", "locked", now - (40 + dayOffset) * day)
        val locked = File(root, "personal.sqlite3.before-locked-2")
        val secret = temporary.newFile("outside-secret").apply { writeText("outside-content") }
        val symlink = File(root, "agent-workflow.json")
        Files.createSymbolicLink(symlink.toPath(), secret.toPath())
        val lockedChannel = FileChannel.open(locked.toPath(), StandardOpenOption.WRITE)
        val lock = lockedChannel.tryLock()
        assertNotNull(lock)
        try {
            val result = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
            assertTrue(secret.isFile && secret.readText() == "outside-content")
            assertTrue(Files.isSymbolicLink(symlink.toPath()))
            assertTrue(locked.isFile && locked.readText() == "locked")
            assertEquals(0, result.getJSONArray("actions").length())
            val skipRows = skipped(result)
            assertTrue(skipRows.contains("migration-backup:in_use"))
            assertTrue(skipRows.contains("legacy:outside_or_symlink"))
        } finally {
            lock.release()
            lockedChannel.close()
        }
        // An external ticket directory is refused without touching anything outside the data directory.
        val outside = temporary.newFolder("outside-target")
        val outsideFile = File(outside, "secret.txt").apply { writeText("outside-target") }
        val outsideDeliverables = JSONArray().put(JSONObject().put("kind", "card").put("name", "卡").put("cardId", "missing"))
        orchestrator(root, listOf(ticket("ticket-outside", outside.absolutePath, Instant.ofEpochMilli(now - 10 * day).toString(),
            JSONObject().put("state", "ready").put("summary", "").put("at", Instant.ofEpochMilli(now - 11 * day).toString()), outsideDeliverables)),
            mapOf("report-deliverables:ticket-outside:${Instant.ofEpochMilli(now - 11 * day)}" to outsideDeliverables))
        val refused = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals("outside-target", outsideFile.readText())
        assertTrue(skipped(refused).contains("task-work:outside"))
    }

    @Test fun readOnlyBackupIsNotPermanentlyInUse() {
        val root = temporary.newFolder("readonly")
        card(root, "卡片")
        for (index in 0..2) file(root, "personal.sqlite3.before-ro-$index", "copy", now - (42 - index) * day)
        val readOnly = File(root, "personal.sqlite3.before-ro-0")
        assertTrue(readOnly.setWritable(false))
        try {
            val result = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
            assertFalse(skipped(result).contains("migration-backup:in_use"))
            assertFalse(readOnly.exists())
            assertTrue(File(root, "retired/$date/migration-backup/personal.sqlite3.before-ro-0").isFile)
        } finally {
            readOnly.setWritable(true)
        }
    }

    @Test fun diagnosticsRollsBySizeAndLeavesActiveTrace() {
        val root = temporary.newFolder("diagnostics")
        card(root, "卡片")
        val policy = DataDirectoryManifest.defaults.copy(diagnosticsMaxDays = 365, diagnosticsMaxBytes = 120)
        val traces = File(root, "diagnostics/v2/traces")
        for (index in 1..4) {
            val directory = File(traces, "trace-$index").apply { mkdirs() }
            write(File(directory, "0000000000000001-seg.jsonl"), "x".repeat(40), now - (10 - index) * day)
        }
        File(traces, "active-trace").apply { mkdirs() }
        write(File(traces, "active-trace/0000000000000001-seg.jsonl"), "x".repeat(40), now - 20 * day)
        val result = DataDirectoryMaintenance(root, policy, clock = { now }, activeTraceIds = { setOf("active-trace") },
            libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertFalse(Files.exists(traces.resolve("trace-1").toPath()))
        assertTrue(Files.exists(traces.resolve("active-trace").toPath()))
        assertTrue(result.getJSONArray("actions").toString().contains("diagnostics-trace"))
    }

    @Test fun emptyFirstRunWritesStateAndReceiptAndLaterEmptyRunUpdatesTime() {
        val root = temporary.newFolder("empty")
        card(root, "卡片")
        val first = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(first.getBoolean("firstRun"))
        assertEquals(0, first.getJSONArray("actions").length())
        val receipt = receiptLines(root).single()
        assertTrue(receipt.getBoolean("firstRun"))
        val state = JSONObject(File(root, ".data-maintenance/state.json").readText())
        assertTrue(state.getBoolean("initialized"))
        assertEquals(now, state.getLong("lastCleanupAt"))
        val later = now + 2 * day
        val second = DataDirectoryMaintenance(root, clock = { later }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertFalse(second.getBoolean("firstRun"))
        assertEquals(0, second.getJSONArray("actions").length())
        assertEquals(2, receiptLines(root).size)
        assertEquals(later, JSONObject(File(root, ".data-maintenance/state.json").readText()).getLong("lastCleanupAt"))
    }

    private fun crash(root: File, now: Long) {
        // The child process takes the data-directory lease itself, so this JVM lets go first.
        leases.firstOrNull { it.directory == root }?.let { it.close(); leases -= it }
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
            DataDirectoryMaintenanceCrashFixture::class.java.name, root.absolutePath, now.toString())
            .redirectErrorStream(true).directory(repoRoot()).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals("child must halt right after its first move: $output", 77, process.waitFor())
    }

    @Test fun reentryAfterKillCompletesWithoutDuplicates() {
        val root = temporary.newFolder("crash")
        card(root, "卡片")
        file(root, "agent-runs.json", "one")
        file(root, "agent-workflow.json", "two")
        file(root, "harness.sqlite3", "three")
        crash(root, now)
        assertFalse("state is not written before the first run finishes", File(root, ".data-maintenance/state.json").exists())
        assertFalse(File(root, "agent-runs.json").exists())
        assertTrue(File(root, "agent-workflow.json").isFile)
        assertTrue(File(root, "harness.sqlite3").isFile)
        assertFalse("interrupted first run writes no receipt", File(root, ".data-maintenance/receipts.jsonl").exists())
        val completed = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(completed.getBoolean("firstRun"))
        assertFalse(File(root, "agent-workflow.json").exists())
        assertFalse(File(root, "harness.sqlite3").exists())
        assertEquals("two", File(root, "retired/$date/legacy/agent-workflow.json").readText())
        assertEquals("three", File(root, "retired/$date/legacy/harness.sqlite3").readText())
        assertTrue(File(root, ".data-maintenance/state.json").isFile)
        assertEquals(1, receiptLines(root).size)
    }

    @Test fun aDirectoryMovedHalfwayIsCompletedOnTheNextRun() {
        val root = temporary.newFolder("half")
        card(root, "卡片")
        val trace = File(root, "diagnostics/v2/traces/half-trace").apply { mkdirs() }
        write(File(trace, "0000000000000001-seg.jsonl"), "x", now - 20 * day)
        val report = File(root, "diagnostics/v2/reports/half-trace").apply { mkdirs() }
        write(File(report, "report.json"), "{}", now - 20 * day)
        DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        // Simulate a kill between the trace and its report: put only the trace back in place.
        val retiredTrace = File(root, "retired/$date/diagnostics-trace/half-trace")
        assertTrue(retiredTrace.isDirectory)
        assertTrue(File(root, "retired/$date/diagnostics-report/half-trace").isDirectory)
        trace.mkdirs()
        write(File(trace, "0000000000000001-seg.jsonl"), "x", now - 20 * day)
        val second = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertFalse(trace.exists())
        assertTrue(File(root, "retired/$date/diagnostics-trace/half-trace-1").isDirectory)
        assertEquals(1, actions(second).getValue("diagnostics-trace").getInt("count"))
    }

    @Test fun directoriesOutsideTheDataDirectoryAreNeverTouched() {
        val root = temporary.newFolder("siblings")
        card(root, "卡片")
        val backups = temporary.newFolder("reduction-backups").also { write(File(it, "backup.bin"), "backup") }
        val work = temporary.newFolder("reduction-work").also { write(File(it, "run.txt"), "work") }
        file(root, "agent-runs.json", "one")
        DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals("backup", File(backups, "backup.bin").readText())
        assertEquals("work", File(work, "run.txt").readText())
    }

    private fun trace(events: List<Pair<String, String>>): JSONArray =
        JSONArray(events.map { (event, state) -> JSONObject().put("event", event).put("state", state) })

    @Test fun documentedStateMachineMatchesActualCleanupReceipts() {
        val traces = ArrayList<JSONArray>()

        val dc01Root = temporary.newFolder("dc01")
        card(dc01Root, "卡片")
        file(dc01Root, "agent-runs.json", "one")
        val dc01 = DataDirectoryMaintenance(dc01Root, clock = { now }, libraryOpened = opened(dc01Root), lease = lease(dc01Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(dc01.getBoolean("firstRun"))
        assertTrue(File(dc01Root, "retired/$date/legacy/agent-runs.json").isFile)
        traces += trace(listOf("DC01" to "Ready"))

        val dc02Root = temporary.newFolder("dc02")
        card(dc02Root, "卡片")
        val dc02 = DataDirectoryMaintenance(dc02Root, clock = { now }, libraryOpened = opened(dc02Root), lease = lease(dc02Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(dc02.getBoolean("firstRun"))
        assertEquals(0, dc02.getJSONArray("actions").length())
        traces += trace(listOf("DC02" to "Ready"))

        val dc03Root = temporary.newFolder("dc03")
        card(dc03Root, "卡片")
        file(dc03Root, "agent-runs.json", "one")
        file(dc03Root, "agent-workflow.json", "two")
        crash(dc03Root, now)
        assertFalse(File(dc03Root, ".data-maintenance/state.json").exists())
        val dc03 = DataDirectoryMaintenance(dc03Root, clock = { now }, libraryOpened = opened(dc03Root), lease = lease(dc03Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(dc03.getBoolean("firstRun"))
        assertTrue(File(dc03Root, "retired/$date/legacy/agent-workflow.json").isFile)
        traces += trace(listOf("DC03" to "Fresh", "DC01" to "Ready"))

        val dc04Root = temporary.newFolder("dc04")
        card(dc04Root, "卡片")
        file(dc04Root, "agent-runs.json", "one")
        DataDirectoryMaintenance(dc04Root, clock = { now }, libraryOpened = opened(dc04Root), lease = lease(dc04Root), unfinishedTraceIds = { emptySet() }).cleanup()
        file(dc04Root, "agent-workflow.json", "two")
        batch(dc04Root, "2020-01-01", now - 3000 * day)
        for (offset in 1L..29L) {
            DataDirectoryMaintenance(dc04Root, clock = { now + offset * day }, libraryOpened = opened(dc04Root), lease = lease(dc04Root), unfinishedTraceIds = { emptySet() }).cleanup()
            assertTrue("today's batch needs its 30 calendar days", File(dc04Root, "retired/$date").isDirectory)
            if (offset == 4L) assertFalse("five run days release the pre-existing batch", File(dc04Root, "retired/2020-01-01").exists())
        }
        file(dc04Root, "review-question.json", "three")
        val dc04 = DataDirectoryMaintenance(dc04Root, clock = { now + 30 * day }, libraryOpened = opened(dc04Root), lease = lease(dc04Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertFalse(dc04.getBoolean("firstRun"))
        assertEquals(1, actions(dc04).getValue("legacy").getInt("count"))
        assertEquals(1, actions(dc04).getValue("retired").getInt("count"))
        traces += trace(listOf("DC01" to "Ready", "DC04" to "Ready"))

        val dc05Root = temporary.newFolder("dc05")
        card(dc05Root, "卡片")
        DataDirectoryMaintenance(dc05Root, clock = { now }, libraryOpened = opened(dc05Root), lease = lease(dc05Root), unfinishedTraceIds = { emptySet() }).cleanup()
        val dc05 = DataDirectoryMaintenance(dc05Root, clock = { now + day }, libraryOpened = opened(dc05Root), lease = lease(dc05Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals(0, dc05.getJSONArray("actions").length())
        assertEquals(now + day, JSONObject(File(dc05Root, ".data-maintenance/state.json").readText()).getLong("lastCleanupAt"))
        traces += trace(listOf("DC02" to "Ready", "DC05" to "Ready"))

        val dc06Root = temporary.newFolder("dc06")
        card(dc06Root, "卡片")
        file(dc06Root, "harness.sqlite3", "first")
        DataDirectoryMaintenance(dc06Root, clock = { now }, libraryOpened = opened(dc06Root), lease = lease(dc06Root), unfinishedTraceIds = { emptySet() }).cleanup()
        file(dc06Root, "agent-runs.json", "one")
        file(dc06Root, "agent-workflow.json", "two")
        crash(dc06Root, now)
        assertTrue(JSONObject(File(dc06Root, ".data-maintenance/state.json").readText()).getBoolean("initialized"))
        assertTrue(File(dc06Root, "agent-workflow.json").isFile)
        val dc06 = DataDirectoryMaintenance(dc06Root, clock = { now }, libraryOpened = opened(dc06Root), lease = lease(dc06Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertFalse(dc06.getBoolean("firstRun"))
        assertTrue(File(dc06Root, "retired/$date/legacy/agent-workflow.json").isFile)
        traces += trace(listOf("DC01" to "Ready", "DC06" to "Ready", "DC04" to "Ready"))

        val dc07Root = temporary.newFolder("dc07")
        card(dc07Root, "卡片")
        DataDirectoryMaintenance(dc07Root, clock = { now }, libraryOpened = opened(dc07Root), lease = lease(dc07Root), unfinishedTraceIds = { emptySet() }).cleanup()
        val target = temporary.newFile("dc07-outside").apply { writeText("keep") }
        Files.createSymbolicLink(File(dc07Root, "agent-workflow.json").toPath(), target.toPath())
        file(dc07Root, "unknown.bin", "unknown")
        val dc07 = DataDirectoryMaintenance(dc07Root, clock = { now + day }, libraryOpened = opened(dc07Root), lease = lease(dc07Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(skipped(dc07).contains("legacy:outside_or_symlink"))
        assertEquals("unknown", File(dc07Root, "unknown.bin").readText())
        assertEquals("keep", target.readText())
        traces += trace(listOf("DC02" to "Ready", "DC07" to "Ready"))

        val dc08Root = temporary.newFolder("dc08")
        card(dc08Root, "卡片")
        DataDirectoryMaintenance(dc08Root, clock = { now }, libraryOpened = opened(dc08Root), lease = lease(dc08Root), unfinishedTraceIds = { emptySet() }).cleanup()
        file(dc08Root, "harness.sqlite3", "manual")
        val dc08 = DataDirectoryMaintenance(dc08Root, clock = { now + day }, libraryOpened = opened(dc08Root), lease = lease(dc08Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(dc08.has("actions") && dc08.has("skipped") && dc08.has("retainedWork"))
        assertFalse(dc08.getBoolean("firstRun"))
        traces += trace(listOf("DC02" to "Ready", "DC08" to "Ready"))

        val dc09Root = temporary.newFolder("dc09")
        file(dc09Root, "personal.sqlite3", "")
        file(dc09Root, "agent-runs.json", "kept")
        val dc09 = DataDirectoryMaintenance(dc09Root, clock = { now }, libraryOpened = opened(dc09Root), lease = lease(dc09Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals("library_unhealthy", dc09.getString("status"))
        assertTrue(File(dc09Root, "agent-runs.json").isFile)
        assertFalse(File(dc09Root, ".data-maintenance").exists())
        traces += trace(listOf("DC09" to "Fresh"))

        val dc10Root = temporary.newFolder("dc10")
        card(dc10Root, "卡片")
        file(dc10Root, "agent-runs.json", "one")
        DataDirectoryMaintenance(dc10Root, clock = { now }, libraryOpened = opened(dc10Root), lease = lease(dc10Root), unfinishedTraceIds = { emptySet() }).cleanup()
        val dc10 = DataDirectoryMaintenance(dc10Root, clock = { now + 40 * day }, libraryOpened = opened(dc10Root), lease = lease(dc10Root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertTrue(File(dc10Root, "retired/$date/legacy/agent-runs.json").isFile)
        assertFalse(actions(dc10).containsKey("retired"))
        traces += trace(listOf("DC01" to "Ready", "DC10" to "Ready"))

        val evidence = File(repoRoot(), "app/desktop-host/build/data-directory-cleanup-evidence.json")
        evidence.parentFile.mkdirs()
        evidence.writeText(JSONArray().apply { traces.forEach(::put) }.toString(2))
        val script = File(repoRoot(), "dev/checks/app/desktop-host/data-cleanup.mjs")
        val process = ProcessBuilder("node", script.path, evidence.path).directory(repoRoot()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
    }

    /** The old health check only looked at the files; this launch never opened the library. */
    @Test fun cleanupRunsOnlyAfterThisLaunchOpenedTheLibrary() {
        val root = temporary.newFolder("not-opened")
        card(root, "卡片")
        file(root, "agent-runs.json", "legacy-agent")
        val result = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = { false }, lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals("library_unhealthy", result.getString("status"))
        assertEquals("legacy-agent", File(root, "agent-runs.json").readText())
        assertFalse(File(root, ".data-maintenance").exists())
        assertFalse(File(root, "retired").exists())
    }

    @Test fun openFlagNeedsAFinishedLibrary() {
        val root = temporary.newFolder("open-flag")
        val health = LibraryHealth()
        assertFalse(health.isOpen)
        health.confirmOpened(root)
        assertFalse("a missing database is not an open", health.isOpen)
        File(root, "personal.sqlite3").writeText("")
        health.confirmOpened(root)
        assertFalse("an empty database is not an open", health.isOpen)
        File(root, "personal.sqlite3").writeText("sqlite")
        File(root, "personal-library-recovery/session").mkdirs()
        health.confirmOpened(root)
        assertFalse("a pending recovery is not an open", health.isOpen)
        File(root, "personal-library-recovery").deleteRecursively()
        health.confirmOpened(root)
        assertTrue(health.isOpen)
    }

    /** No data-directory path may be written in the cleanup module: the manifest is the only source. */
    @Test fun maintenanceModuleHasNoDataDirectoryPathLiterals() {
        val source = File(repoRoot(), "app/desktop-host/src/host/DataDirectoryMaintenance.kt").readText()
        val literals = stringLiterals(source)
        for (entry in DataDirectoryManifest.entries) {
            for (path in entry.paths) {
                if (path == "(未登记)") continue
                val bare = path.trimEnd('/')
                // A path is a literal when it carries the separator or names a file. Bare directory
                // names ("retired") also label receipts, so they are checked through the separator.
                assertFalse("$bare must come from the manifest",
                    literals.any { it == path || it.startsWith("$bare/") || it.startsWith("$bare\\") })
                if ('.' in bare) assertFalse("$bare must come from the manifest", literals.contains(bare))
            }
        }
        // The only slash left in a literal is the one join separator.
        for (literal in literals.filter { '/' in it }) assertEquals("unexpected path literal: $literal", "/", literal)
        assertTrue(literals.contains("state.json") && literals.contains("receipts.jsonl"))
    }

    private fun stringLiterals(source: String): List<String> {
        val result = ArrayList<String>()
        var index = 0
        while (index < source.length) {
            val character = source[index]
            when {
                character == '/' && index + 1 < source.length && source[index + 1] == '/' -> {
                    while (index < source.length && source[index] != '\n') index++
                }
                character == '/' && index + 1 < source.length && source[index + 1] == '*' -> {
                    index += 2
                    while (index + 1 < source.length && !(source[index] == '*' && source[index + 1] == '/')) index++
                    index += 2
                }
                character == '\'' -> {
                    index++
                    while (index < source.length && source[index] != '\'') { if (source[index] == '\\') index++; index++ }
                    index++
                }
                character == '"' -> {
                    index++
                    val text = StringBuilder()
                    while (index < source.length && source[index] != '"') {
                        if (source[index] == '\\' && index + 1 < source.length) index++
                        text.append(source[index]); index++
                    }
                    result += text.toString(); index++
                }
                else -> index++
            }
        }
        return result
    }

    /** Evidence for the documented numbers: 10,000 traces and 1,000 event files. */
    @Test fun largeDirectoryStaysInsideTheRunBudget() {
        val root = temporary.newFolder("large")
        card(root, "卡片")
        val traces = File(root, "diagnostics/v2/traces").apply { mkdirs() }
        for (index in 0 until 10_000) {
            val directory = File(traces, "trace-%05d".format(index)).apply { mkdirs() }
            File(directory, "0000000000000001-seg.jsonl").writeText("{}")
        }
        val evidence = File(root, "diagnostics/v2/evidence/aa").apply { mkdirs() }
        for (index in 0 until 1_000) File(evidence, "e%04d".format(index)).writeText("x")
        val maintenance = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root),
            lease = lease(root), unfinishedTraceIds = { emptySet() })
        val settingsStart = System.nanoTime()
        val usage = maintenance.usage()
        val settingsMillis = (System.nanoTime() - settingsStart) / 1_000_000
        val cleanupStart = System.nanoTime()
        val result = maintenance.cleanup()
        val cleanupMillis = (System.nanoTime() - cleanupStart) / 1_000_000
        println("data-directory benchmark: settings=${settingsMillis}ms cleanup=${cleanupMillis}ms " +
            "traces=${traces.listFiles()!!.size} events=${evidence.listFiles()!!.size}")
        assertTrue("settings must not block: ${settingsMillis}ms", settingsMillis < 3_000)
        assertTrue("cleanup must respect its budget: ${cleanupMillis}ms", cleanupMillis < 8_000)
        assertEquals("done", result.getString("status"))
        assertTrue(usage.has("usage"))
        assertTrue("the roll inspects at most its per-run budget", traces.listFiles()!!.size >= 9_500)
    }

    @Test fun closeWaitsForTheRunningCleanupBeforeExit() {
        val root = temporary.newFolder("close-wait")
        card(root, "卡片")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val maintenance = DataDirectoryMaintenance(root, clock = { now },
            libraryOpened = { entered.countDown(); release.await(5, TimeUnit.SECONDS); true },
            lease = lease(root), unfinishedTraceIds = { emptySet() })
        val worker = Thread({ maintenance.cleanup() }, "cleanup-worker").apply { start() }
        assertTrue("cleanup must enter its run", entered.await(5, TimeUnit.SECONDS))
        val closer = Thread({ maintenance.close() }, "cleanup-closer").apply { start() }
        Thread.sleep(150)
        assertTrue("exit must wait for the running cleanup", closer.isAlive)
        release.countDown()
        closer.join(5_000)
        worker.join(5_000)
        assertFalse("close returned after the run", closer.isAlive)
        assertFalse("cleanup ended", worker.isAlive)
    }

    @Test fun tracesOfUnfinishedWorkAreNeverCleaned() {
        val root = temporary.newFolder("unfinished")
        card(root, "卡片")
        write(File(root, "diagnostics/v2/traces/long-task/0000000000000001-seg.jsonl"), "x", now - 30 * day)
        val unknown = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root),
            unfinishedTraceIds = { null }).cleanup()
        assertTrue("an expired trace is kept when the host cannot say", File(root, "diagnostics/v2/traces/long-task").isDirectory)
        assertTrue(skipped(unknown).contains("diagnostics-trace:unfinished_unknown"))
        val named = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root),
            unfinishedTraceIds = { setOf("long-task") }).cleanup()
        assertTrue(File(root, "diagnostics/v2/traces/long-task").isDirectory)
        assertTrue(skipped(named).contains("diagnostics-trace:active"))
        val finished = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root),
            unfinishedTraceIds = { emptySet() }).cleanup()
        assertFalse(File(root, "diagnostics/v2/traces/long-task").exists())
        assertEquals(1, actions(finished).getValue("diagnostics-trace").getInt("count"))
    }

    @Test fun cleanupRunsNothingWhenAnotherHolderHasTheDataDirectoryLease() {
        val root = temporary.newFolder("leased")
        card(root, "卡片")
        file(root, "agent-runs.json", "legacy-agent")
        val running = DataDirectoryLock.acquire(root)
        try {
            // A FileLock belongs to the whole JVM, so a second acquisition is refused exactly like a
            // second process holding the data directory.
            val unavailable = runCatching { DataDirectoryLock.acquire(root) }.getOrNull()
            assertNull(unavailable)
            val refused = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = unavailable, unfinishedTraceIds = { emptySet() }).cleanup()
            assertEquals("no_lease", refused.getString("status"))
            assertEquals("legacy-agent", File(root, "agent-runs.json").readText())
            assertFalse(File(root, ".data-maintenance").exists())
            assertFalse(File(root, "retired").exists())
        } finally {
            running.close()
        }
        val accepted = DataDirectoryMaintenance(root, clock = { now }, libraryOpened = opened(root), lease = lease(root), unfinishedTraceIds = { emptySet() }).cleanup()
        assertEquals("done", accepted.getString("status"))
        assertFalse(File(root, "agent-runs.json").exists())
    }

    private fun repoRoot(): File {
        var current = File(System.getProperty("user.dir")).absoluteFile
        while (current.parentFile != null && !File(current, "settings.gradle.kts").isFile) current = current.parentFile
        return current
    }
}
