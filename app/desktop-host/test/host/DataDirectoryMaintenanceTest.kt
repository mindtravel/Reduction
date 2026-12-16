package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

class DataDirectoryMaintenanceTest {
    @get:Rule val temporary = TemporaryFolder()

    private val now = Instant.parse("2026-12-16T12:00:00Z").toEpochMilli()
    private val day = 24L * 60L * 60L * 1000L
    private val date = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault()).toString()

    private fun write(file: File, text: String, modified: Long = now) {
        file.parentFile.mkdirs()
        file.writeText(text)
        assertTrue(file.setLastModified(modified))
    }

    private fun file(root: File, relative: String, text: String = relative, modified: Long = now): File =
        File(root, relative).also { write(it, text, modified) }

    private fun card(root: File, title: String): String {
        val store = PersonalStore(JdbcLedger(File(root, "personal.sqlite3")))
        val id = CardId.new()
        try {
            store.transaction { put(Card(id, title, document = "<p>$title</p>")) }
        } finally {
            store.close()
        }
        return id.value
    }

    private fun ticket(
        id: String,
        directory: String?,
        ended: String?,
        report: JSONObject? = null,
        deliverables: JSONArray? = null,
    ): JSONObject {
        val assignments = ArrayList<JSONObject>()
        if (report != null) {
            assignments += JSONObject().put("id", "assignment-$id").put("state", "ended").put("report", report)
        }
        return JSONObject().put("id", id).put("title", id)
            .put("mandate", JSONObject())
            .put("channels", JSONArray())
            .put("assignments", JSONArray(assignments))
            .put("inputs", JSONArray())
            .put("undelivered", JSONArray())
            .put("createdAt", Instant.ofEpochMilli(now - 20 * day).toString())
            .put("updatedAt", Instant.ofEpochMilli(now - 10 * day).toString())
            .put("origin", JSONObject().put("triggerId", "t").put("triggerIds", JSONArray()))
            .apply {
                if (directory != null) put("execution", JSONObject().put("name", "name").put("directory", directory).put("assignment", "a"))
                if (ended != null) put("ended", JSONObject().put("at", ended).put("by", "executor").put("outcome", "completed"))
            }
    }

    private fun orchestrator(root: File, tickets: List<JSONObject>, deliverables: Map<String, JSONArray>) {
        val database = File(root, "native-runtime/superagent-beta/orchestrator.sqlite3")
        database.parentFile.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:" + database.absolutePath).use { connection ->
            connection.createStatement().use { statement ->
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

    @Test fun defaultsAndDocumentedManifestAreOneTable() {
        val defaults = DataDirectoryManifest.defaults
        assertEquals(30, defaults.legacyRetiredDays)
        assertEquals(2, defaults.migrationKeepCount)
        assertEquals(14, defaults.migrationMinDays)
        assertEquals(30, defaults.retiredPurgeDays)
        assertEquals(14, defaults.diagnosticsMaxDays)
        assertEquals(500L * 1024 * 1024, defaults.diagnosticsMaxBytes)
        assertEquals(7, defaults.taskWorkDays)
        val document = File(repoRoot(), "docs/data/storage/data-directory.md").readText()
        for (entry in DataDirectoryManifest.entries) {
            if (entry.policy == DataDirectoryPolicy.UNKNOWN) continue
            for (path in entry.paths) assertTrue("documented manifest is missing $path", document.contains(path))
        }
        for (value in listOf("30 天", "2 份", "14 天", "500 MB", "7 天")) {
            assertTrue("documented defaults are missing $value", document.contains(value))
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

        // Legacy files and directories.
        file(root, "agent-runs.json", "legacy-agent")
        write(File(root, "agent-runs.json.events/one.jsonl"), "legacy-event")
        file(root, "agent-workflow.json", "legacy-workflow")
        file(root, "chat_history.json", "legacy-chat")
        file(root, "chat_history.json.context", "active-context")
        write(File(root, "cards/old.md"), "old-card")
        file(root, "memos.json", "old-memos")
        file(root, "appearance.json", "old-appearance")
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

        // Diagnostics v1 is read-only; v2 has an expired trace, its evidence, a recent trace and an active trace.
        file(root, "diagnostics/v1/manifest.json", "{\"schemaVersion\":1}")
        write(File(root, "diagnostics/v1/traces/legacy.jsonl"), "legacy-trace")
        val oldHash = "a".repeat(64)
        val recentHash = "b".repeat(64)
        val activeHash = "c".repeat(64)
        write(File(root, "diagnostics/v2/traces/old-trace/0000000000000001-seg.jsonl"), JSONObject()
            .put("dataRef", JSONObject().put("sha256", oldHash)).toString() + "\n", now - 20 * day)
        write(File(root, "diagnostics/v2/evidence/aa/$oldHash"), "old-evidence", now - 20 * day)
        write(File(root, "diagnostics/v2/traces/recent-trace/0000000000000001-seg.jsonl"),
            JSONObject().put("dataRef", JSONObject().put("sha256", recentHash)).toString() + "\n", now - 1 * day)
        write(File(root, "diagnostics/v2/evidence/bb/$recentHash"), "recent-evidence", now - 1 * day)
        write(File(root, "diagnostics/v2/traces/active-trace/0000000000000001-seg.jsonl"),
            JSONObject().put("dataRef", JSONObject().put("sha256", activeHash)).toString() + "\n", now - 30 * day)
        write(File(root, "diagnostics/v2/evidence/cc/$activeHash"), "active-evidence", now - 30 * day)

        // Exports, unknown files and a pre-existing retired batch.
        file(root, "exports/user-report.pdf", "user-result")
        file(root, "unknown-note.txt", "unknown-content")
        write(File(root, "retired/2020-01-01/legacy/ancient.txt"), "ancient", now - 3000 * day)

        val maintenance = DataDirectoryMaintenance(root, policy, clock = { clock },
            activeTraceIds = { setOf("active-trace") })
        return cardId to maintenance
    }

    @Test fun rulesMoveEachClassAndFirstRunNeverDeletes() {
        val root = temporary.newFolder("data")
        val (cardId, maintenance) = fullFixture(root)
        val first = maintenance.cleanup()
        assertTrue(first.getBoolean("firstRun"))
        assertEquals("done", first.getString("status"))

        // Legacy entries moved, current active files kept.
        assertFalse(File(root, "agent-runs.json").exists())
        assertFalse(File(root, "agent-runs.json.events").exists())
        assertFalse(File(root, "cards").exists())
        assertFalse(File(root, "chat_history.json").exists())
        assertFalse(File(root, "harness.sqlite3").exists())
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

        // Diagnostics: old trace and orphan evidence moved; recent, active and v1 untouched.
        assertFalse(File(root, "diagnostics/v2/traces/old-trace").exists())
        assertFalse(File(root, "diagnostics/v2/evidence/aa/${"a".repeat(64)}").exists())
        assertTrue(File(root, "retired/$date/diagnostics-trace/old-trace").isDirectory)
        assertTrue(File(root, "retired/$date/diagnostics-evidence/${"a".repeat(64)}").isFile)
        assertTrue(File(root, "diagnostics/v2/traces/recent-trace").isDirectory)
        assertTrue(File(root, "diagnostics/v2/traces/active-trace").isDirectory)
        assertTrue(File(root, "diagnostics/v2/evidence/bb/${"b".repeat(64)}").isFile)
        assertTrue(File(root, "diagnostics/v2/evidence/cc/${"c".repeat(64)}").isFile)
        assertTrue(File(root, "diagnostics/v1/traces/legacy.jsonl").isFile)
        assertTrue(File(root, "diagnostics/v1/manifest.json").isFile)

        // Task work: only the ended old delivered-card directory moves; retained categories stay and are listed.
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

        // User exports, unknown files and pre-existing retired batch are untouched on the first run.
        assertEquals("user-result", File(root, "exports/user-report.pdf").readText())
        assertEquals("unknown-content", File(root, "unknown-note.txt").readText())
        assertEquals("ancient", File(root, "retired/2020-01-01/legacy/ancient.txt").readText())

        val receipt = receiptLines(root).single()
        val moved = actions(receipt)
        assertEquals(10, moved.getValue("legacy").getInt("count"))
        assertEquals(2, moved.getValue("migration-backup").getInt("count"))
        assertEquals(1, moved.getValue("diagnostics-trace").getInt("count"))
        assertEquals(1, moved.getValue("diagnostics-evidence").getInt("count"))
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

        // Second run: only now may the old retired batch be deleted.
        val second = DataDirectoryMaintenance(root, clock = { now + day }, activeTraceIds = { setOf("active-trace") }).cleanup()
        assertFalse(second.getBoolean("firstRun"))
        assertEquals(1, actions(second).getValue("retired").getInt("count"))
        assertFalse(File(root, "retired/2020-01-01").exists())
        assertEquals("user-result", File(root, "exports/user-report.pdf").readText())
        assertEquals(2, receiptLines(root).size)
    }

    @Test fun safetyBoundariesProtectOutsideSymlinkLockedAndInUseFiles() {
        val root = temporary.newFolder("boundary")
        for (dayOffset in 0..2) file(root, "personal.sqlite3.before-locked-$dayOffset", "locked", now - (40 + dayOffset) * day)
        val locked = File(root, "personal.sqlite3.before-locked-2")
        val secret = temporary.newFile("outside-secret").apply { writeText("outside-content") }
        val symlink = File(root, "agent-workflow.json")
        Files.createSymbolicLink(symlink.toPath(), secret.toPath())
        val lockedChannel = FileChannel.open(locked.toPath(), StandardOpenOption.WRITE)
        val lock = lockedChannel.tryLock()
        assertNotNull(lock)
        try {
            val result = DataDirectoryMaintenance(root, clock = { now }).cleanup()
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
        val refused = DataDirectoryMaintenance(root, clock = { now }).cleanup()
        assertEquals("outside-target", outsideFile.readText())
        assertTrue(skipped(refused).contains("task-work:outside"))
    }

    @Test fun diagnosticsRollsBySizeAndLeavesActiveTrace() {
        val root = temporary.newFolder("diagnostics")
        val policy = DataDirectoryManifest.defaults.copy(diagnosticsMaxDays = 365, diagnosticsMaxBytes = 120)
        val traces = File(root, "diagnostics/v2/traces")
        for (index in 1..4) {
            val hash = index.toString().repeat(64).take(64)
            val directory = File(traces, "trace-$index").apply { mkdirs() }
            write(File(directory, "0000000000000001-seg.jsonl"),
                JSONObject().put("dataRef", JSONObject().put("sha256", hash)).toString() + "\n", now - (10 - index) * day)
            write(File(root, "diagnostics/v2/evidence/${hash.take(2)}/$hash"), "x".repeat(40), now - 10 * day)
        }
        File(traces, "active-trace").apply { mkdirs() }
        val activeHash = "f".repeat(64)
        write(File(traces, "active-trace/0000000000000001-seg.jsonl"),
            JSONObject().put("dataRef", JSONObject().put("sha256", activeHash)).toString() + "\n", now - 20 * day)
        write(File(root, "diagnostics/v2/evidence/ff/$activeHash"), "x".repeat(40), now - 20 * day)
        val result = DataDirectoryMaintenance(root, policy, clock = { now }, activeTraceIds = { setOf("active-trace") }).cleanup()
        assertFalse(Files.exists(traces.resolve("trace-1").toPath()))
        assertTrue(Files.exists(traces.resolve("active-trace").toPath()))
        assertTrue(result.getJSONArray("actions").toString().contains("diagnostics-trace"))
    }

    @Test fun emptyFirstRunWritesStateAndReceiptAndLaterEmptyRunUpdatesTime() {
        val root = temporary.newFolder("empty")
        val first = DataDirectoryMaintenance(root, clock = { now }).cleanup()
        assertTrue(first.getBoolean("firstRun"))
        assertEquals(0, first.getJSONArray("actions").length())
        val receipt = receiptLines(root).single()
        assertTrue(receipt.getBoolean("firstRun"))
        val state = JSONObject(File(root, ".data-maintenance/state.json").readText())
        assertTrue(state.getBoolean("initialized"))
        assertEquals(now, state.getLong("lastCleanupAt"))
        val later = now + 2 * day
        val second = DataDirectoryMaintenance(root, clock = { later }).cleanup()
        assertFalse(second.getBoolean("firstRun"))
        assertEquals(0, second.getJSONArray("actions").length())
        assertEquals(2, receiptLines(root).size)
        assertEquals(later, JSONObject(File(root, ".data-maintenance/state.json").readText()).getLong("lastCleanupAt"))
    }

    private fun crash(root: File, now: Long) {
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
            DataDirectoryMaintenanceCrashFixture::class.java.name, root.absolutePath, now.toString())
            .redirectErrorStream(true).directory(repoRoot()).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals("child must halt right after its first move: $output", 77, process.waitFor())
    }

    @Test fun reentryAfterKillCompletesWithoutDuplicates() {
        val root = temporary.newFolder("crash")
        file(root, "agent-runs.json", "one")
        file(root, "agent-workflow.json", "two")
        file(root, "harness.sqlite3", "three")
        crash(root, now)
        assertFalse("state is not written before the first run finishes", File(root, ".data-maintenance/state.json").exists())
        assertFalse(File(root, "agent-runs.json").exists())
        assertTrue(File(root, "agent-workflow.json").isFile)
        assertTrue(File(root, "harness.sqlite3").isFile)
        assertFalse("interrupted first run writes no receipt", File(root, ".data-maintenance/receipts.jsonl").exists())
        val completed = DataDirectoryMaintenance(root, clock = { now }).cleanup()
        assertTrue(completed.getBoolean("firstRun"))
        assertFalse(File(root, "agent-workflow.json").exists())
        assertFalse(File(root, "harness.sqlite3").exists())
        assertEquals("two", File(root, "retired/$date/legacy/agent-workflow.json").readText())
        assertEquals("three", File(root, "retired/$date/legacy/harness.sqlite3").readText())
        assertTrue(File(root, ".data-maintenance/state.json").isFile)
        assertEquals(1, receiptLines(root).size)
    }

    private fun trace(events: List<Pair<String, String>>): JSONArray =
        JSONArray(events.map { (event, state) -> JSONObject().put("event", event).put("state", state) })

    @Test fun documentedStateMachineMatchesActualCleanupReceipts() {
        val traces = ArrayList<JSONArray>()

        // DC01: first run moves a legacy item to retired, writes state and receipt.
        val dc01Root = temporary.newFolder("dc01")
        file(dc01Root, "agent-runs.json", "one")
        val dc01 = DataDirectoryMaintenance(dc01Root, clock = { now }).cleanup()
        assertTrue(dc01.getBoolean("firstRun"))
        assertTrue(File(dc01Root, "retired/$date/legacy/agent-runs.json").isFile)
        traces += trace(listOf("DC01" to "Ready"))

        // DC02: first run with nothing to move still initializes.
        val dc02Root = temporary.newFolder("dc02")
        val dc02 = DataDirectoryMaintenance(dc02Root, clock = { now }).cleanup()
        assertTrue(dc02.getBoolean("firstRun"))
        assertEquals(0, dc02.getJSONArray("actions").length())
        traces += trace(listOf("DC02" to "Ready"))

        // DC03: killed during first run leaves Fresh; restart resumes to Ready.
        val dc03Root = temporary.newFolder("dc03")
        file(dc03Root, "agent-runs.json", "one")
        file(dc03Root, "agent-workflow.json", "two")
        crash(dc03Root, now)
        assertFalse(File(dc03Root, ".data-maintenance/state.json").exists())
        val dc03 = DataDirectoryMaintenance(dc03Root, clock = { now }).cleanup()
        assertTrue(dc03.getBoolean("firstRun"))
        assertTrue(File(dc03Root, "retired/$date/legacy/agent-workflow.json").isFile)
        traces += trace(listOf("DC03" to "Fresh", "DC01" to "Ready"))

        // DC04: later run moves a new due item and deletes an expired retired batch.
        val dc04Root = temporary.newFolder("dc04")
        file(dc04Root, "agent-runs.json", "one")
        DataDirectoryMaintenance(dc04Root, clock = { now }).cleanup()
        file(dc04Root, "agent-workflow.json", "two")
        write(File(dc04Root, "retired/2020-01-01/legacy/old.txt"), "old", now - 3000 * day)
        val dc04 = DataDirectoryMaintenance(dc04Root, clock = { now + day }).cleanup()
        assertFalse(dc04.getBoolean("firstRun"))
        assertEquals(1, actions(dc04).getValue("legacy").getInt("count"))
        assertEquals(1, actions(dc04).getValue("retired").getInt("count"))
        traces += trace(listOf("DC01" to "Ready", "DC04" to "Ready"))

        // DC05: later run with no due item still writes a receipt and updates the time.
        val dc05Root = temporary.newFolder("dc05")
        DataDirectoryMaintenance(dc05Root, clock = { now }).cleanup()
        val dc05 = DataDirectoryMaintenance(dc05Root, clock = { now + day }).cleanup()
        assertEquals(0, dc05.getJSONArray("actions").length())
        assertEquals(now + day, JSONObject(File(dc05Root, ".data-maintenance/state.json").readText()).getLong("lastCleanupAt"))
        traces += trace(listOf("DC02" to "Ready", "DC05" to "Ready"))

        // DC06: killed during a later run keeps Ready and restart continues.
        val dc06Root = temporary.newFolder("dc06")
        file(dc06Root, "harness.sqlite3", "first")
        DataDirectoryMaintenance(dc06Root, clock = { now }).cleanup()
        file(dc06Root, "agent-runs.json", "one")
        file(dc06Root, "agent-workflow.json", "two")
        crash(dc06Root, now)
        assertTrue(JSONObject(File(dc06Root, ".data-maintenance/state.json").readText()).getBoolean("initialized"))
        assertTrue(File(dc06Root, "agent-workflow.json").isFile)
        val dc06 = DataDirectoryMaintenance(dc06Root, clock = { now }).cleanup()
        assertFalse(dc06.getBoolean("firstRun"))
        assertTrue(File(dc06Root, "retired/$date/legacy/agent-workflow.json").isFile)
        traces += trace(listOf("DC01" to "Ready", "DC06" to "Ready", "DC04" to "Ready"))

        // DC07: safety refusals are skipped without changing state.
        val dc07Root = temporary.newFolder("dc07")
        DataDirectoryMaintenance(dc07Root, clock = { now }).cleanup()
        val target = temporary.newFile("dc07-outside").apply { writeText("keep") }
        Files.createSymbolicLink(File(dc07Root, "agent-workflow.json").toPath(), target.toPath())
        file(dc07Root, "unknown.bin", "unknown")
        val dc07 = DataDirectoryMaintenance(dc07Root, clock = { now + day }).cleanup()
        assertTrue(skipped(dc07).contains("legacy:outside_or_symlink"))
        assertEquals("unknown", File(dc07Root, "unknown.bin").readText())
        assertEquals("keep", target.readText())
        traces += trace(listOf("DC02" to "Ready", "DC07" to "Ready"))

        // DC08: the manual button path is the same cleanup entry and returns the same receipt shape.
        val dc08Root = temporary.newFolder("dc08")
        DataDirectoryMaintenance(dc08Root, clock = { now }).cleanup()
        file(dc08Root, "harness.sqlite3", "manual")
        val dc08 = DataDirectoryMaintenance(dc08Root, clock = { now + day }).cleanup()
        assertTrue(dc08.has("actions") && dc08.has("skipped") && dc08.has("retainedWork"))
        assertFalse(dc08.getBoolean("firstRun"))
        traces += trace(listOf("DC02" to "Ready", "DC08" to "Ready"))

        val evidence = File(repoRoot(), "app/desktop-host/build/data-directory-cleanup-evidence.json")
        evidence.parentFile.mkdirs()
        evidence.writeText(JSONArray().apply { traces.forEach(::put) }.toString(2))
        val script = File(repoRoot(), "dev/checks/app/desktop-host/data-cleanup.mjs")
        val process = ProcessBuilder("node", script.path, evidence.path).directory(repoRoot()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
    }

    private fun repoRoot(): File {
        var current = File(System.getProperty("user.dir")).absoluteFile
        while (current.parentFile != null && !File(current, "settings.gradle.kts").isFile) current = current.parentFile
        return current
    }
}
