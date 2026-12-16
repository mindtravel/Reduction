package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Execution
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketEnd
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class TaskWorkMigrationTest {
    @get:Rule val folder = TemporaryFolder()

    private fun ticket(id: String, directory: String, ended: Boolean = false) = Ticket(
        id, "Sample", "decision", Mandate("explicit", "version", emptyMap(), ActorRef("assistant", "person"), "scope"),
        mutableListOf(), mutableListOf(Assignment("assignment-$id", "running", "2026-12-01T00:00:00.000Z")),
        mutableListOf(), mutableListOf(), "2026-12-01T00:00:00.000Z", "2026-12-01T00:00:00.000Z",
        Origin("source", listOf("source")), ended = if (ended) TicketEnd("2026-12-01T00:01:00.000Z", "person", "completed") else null,
        execution = Execution("sample-$id", directory, "assignment-$id"))

    @Test fun unfinishedTaskDirectoriesAndArtifactRecordsMoveOnceAndStayReentrant() {
        val root = folder.newFolder("migration")
        val data = File(root, "reduction").apply { mkdirs() }
        val oldState = File(data, "native-runtime/superagent-beta")
        val oldWork = File(oldState, "work").apply { mkdirs() }
        val newRoot = File(root, "reduction-work")
        val openId = "a".repeat(32)
        val endedId = "b".repeat(32)
        val openOld = File(oldWork, "sample-$openId").apply { mkdirs() }
        File(openOld, "note.txt").writeText("unfinished bytes")
        val endedOld = File(oldWork, "sample-$endedId").apply { mkdirs() }
        File(endedOld, "old.txt").writeText("finished bytes")
        val identity = key("work-artifacts", "binding", openId)
        val oldArtifact = File(oldState, "work-artifacts/$identity").apply { mkdirs() }
        File(oldArtifact, "original.pdf").writeText("artifact bytes")
        val endedIdentity = key("work-artifacts", "binding", endedId)
        val endedArtifact = File(oldState, "work-artifacts/$endedIdentity").apply { mkdirs() }
        File(endedArtifact, "done.pdf").writeText("done bytes")
        val oldMcp = File(oldWork, "mcp-queries").apply { mkdirs() }
        File(oldMcp, "query.json").writeText("{}")
        val oldStaging = File(data, "native-runtime/command-staging").apply { mkdirs() }
        File(oldStaging, "saved.txt").writeText("staged")
        val workspaces = TicketListStore(File(data, "native-runtime/ticket-workspaces.json"), "ticket-workspaces.json")
        workspaces.write(openId, listOf("lab"))
        val db = File(oldState, "orchestrator.sqlite")
        Store(JdbcSqliteDatabase(db)).use { store ->
            store.tickets.save(ticket(openId, openOld.path))
            store.tickets.save(ticket(endedId, endedOld.path, ended = true))
            store.set("work-artifacts:$identity", JSONObject().put("artifactDir", oldArtifact.path)
                .put("papers", JSONArray()))
            store.set("work-artifacts:$endedIdentity", JSONObject().put("artifactDir", endedArtifact.path)
                .put("papers", JSONArray()))
        }
        val receipt = File(data, "native-runtime/task-work-migration.json")
        val migration = TaskWorkMigration(oldState, data, newRoot, receipt, "binding")
        Store(JdbcSqliteDatabase(db)).use { store ->
            migration.run(store)
            val open = requireNotNull(store.tickets.get(openId))
            val expected = File(newRoot, "work/sample-$openId").canonicalFile
            assertEquals(expected.path, File(requireNotNull(open.execution).directory).canonicalPath)
            val ended = requireNotNull(store.tickets.get(endedId))
            assertEquals(endedOld.canonicalPath, File(requireNotNull(ended.execution).directory).canonicalPath)
            assertEquals("unfinished bytes", File(expected, "note.txt").readText())
            assertFalse(openOld.exists())
            assertTrue("finished task work stays in the old location", endedOld.isDirectory)
            val movedArtifacts = File(newRoot, "work-artifacts/$identity")
            assertEquals("artifact bytes", File(movedArtifacts, "original.pdf").readText())
            assertFalse(oldArtifact.exists())
            val record = requireNotNull(store.get("work-artifacts:$identity") as? JSONObject)
            assertEquals(movedArtifacts.toPath().toAbsolutePath().normalize().toString(),
                File(record.getString("artifactDir")).toPath().toAbsolutePath().normalize().toString())
            assertTrue("a finished task keeps its drafts in the old location", endedArtifact.isDirectory)
            assertEquals("done bytes", File(endedArtifact, "done.pdf").readText())
            assertEquals(endedArtifact.toPath().toAbsolutePath().normalize().toString(),
                File((requireNotNull(store.get("work-artifacts:$endedIdentity") as? JSONObject))
                    .getString("artifactDir")).toPath().toAbsolutePath().normalize().toString())
            assertEquals("{}", File(newRoot, "mcp-queries/query.json").readText())
            assertEquals("staged", File(newRoot, "command-staging/saved.txt").readText())
            assertEquals(listOf("lab"), workspaces.read(openId))
            assertTrue(receipt.isFile)
            val text = JSONObject(receipt.readText())
            assertEquals("completed", text.getString("status"))
            val rows = text.getJSONArray("entries")
            assertTrue((0 until rows.length()).any { rows.getJSONObject(it).optString("key") == "task:$openId" })
            assertTrue((0 until rows.length()).none { rows.getJSONObject(it).optString("key") == "task:$endedId" })
        }
        // A killed cross-volume move leaves the old tree and ticket pointing at it while the new
        // tree is already complete. The next start verifies the two trees and deletes only the old
        // duplicate, then updates the ticket.
        File(oldWork, "sample-$openId").apply { mkdirs() }.let { File(it, "note.txt").writeText("unfinished bytes") }
        Store(JdbcSqliteDatabase(db)).use { store ->
            val current = requireNotNull(store.tickets.get(openId))
            current.execution = requireNotNull(current.execution).copy(directory = File(oldWork, "sample-$openId").path)
            store.tickets.save(current)
            TaskWorkMigration(oldState, data, newRoot, receipt, "binding").run(store)
            assertFalse(File(oldWork, "sample-$openId").exists())
            assertEquals("unfinished bytes", File(newRoot, "work/sample-$openId/note.txt").readText())
            assertEquals(File(newRoot, "work/sample-$openId").canonicalPath,
                File(requireNotNull(requireNotNull(store.tickets.get(openId)).execution).directory).canonicalPath)
        }
    }

    @Test fun failedMigrationKeepsTheOldFolderReadableAndRecordsTheTaskFailure() {
        val root = folder.newFolder("failed")
        val data = File(root, "reduction").apply { mkdirs() }
        val oldState = File(data, "native-runtime/superagent-beta")
        val oldWork = File(oldState, "work").apply { mkdirs() }
        val newRoot = File(root, "reduction-work")
        val ticketId = "c".repeat(32)
        val oldTicket = File(oldWork, "sample-$ticketId").apply { mkdirs() }
        File(oldTicket, "keep.txt").writeText("old bytes")
        val conflict = File(newRoot, "work/sample-$ticketId").apply { mkdirs() }
        File(conflict, "different.txt").writeText("new bytes")
        val db = File(oldState, "orchestrator.sqlite")
        Store(JdbcSqliteDatabase(db)).use { it.tickets.save(ticket(ticketId, oldTicket.path)) }
        val receipt = File(data, "native-runtime/task-work-migration.json")
        Store(JdbcSqliteDatabase(db)).use { store ->
            TaskWorkMigration(oldState, data, newRoot, receipt, "binding").run(store)
            val current = requireNotNull(store.tickets.get(ticketId))
            assertEquals(oldTicket.canonicalPath, File(requireNotNull(current.execution).directory).canonicalPath)
            assertEquals("old bytes", File(oldTicket, "keep.txt").readText())
            assertEquals("new bytes", File(conflict, "different.txt").readText())
            val failure = requireNotNull(store.get(TaskWorkMigration.MIGRATION_FAILURE_PREFIX + ticketId) as? JSONObject)
            assertEquals("failed", failure.getString("status"))
            assertTrue(failure.getString("detail").contains("different"))
            assertEquals("partial", JSONObject(receipt.readText()).getString("status"))
        }
    }

    @Test fun deletingOneTaskDirectoryRejectsOutsideOtherAndLinkedTargets() {
        val root = folder.newFolder("delete")
        val workRoot = File(root, "reduction-work")
        val taskRoot = File(workRoot, "work").apply { mkdirs() }
        val ticketId = "d".repeat(32)
        val otherId = "e".repeat(32)
        // The task itself chooses the directory name; nothing appends the ticket id.
        val own = File(taskRoot, "fix-typo").apply { mkdirs() }
        File(own, "file.txt").writeText("own")
        val other = File(taskRoot, "other-task").apply { mkdirs() }
        File(other, "file.txt").writeText("other")
        val outside = File(root, "outside").apply { mkdirs() }
        File(outside, "keep.txt").writeText("outside")
        val guard = TaskWorkDirectory(taskRoot)
        assertThrows(IllegalArgumentException::class.java) { guard.delete(ticketId, outside, outside) }
        assertTrue(outside.isDirectory)
        assertThrows(IllegalArgumentException::class.java) { guard.delete(ticketId, own, other) }
        assertTrue(File(other, "file.txt").isFile)
        val link = File(taskRoot, "linked")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) { guard.delete(ticketId, link, link) }
        assertTrue(File(outside, "keep.txt").isFile)
        assertThrows(IllegalArgumentException::class.java) { guard.delete(ticketId, other, own) }
        guard.delete(ticketId, own, own)
        assertFalse(own.exists())
        assertTrue(other.isDirectory)
    }

    @Test fun directoryLinksMoveAsLinksAndVerifyOnTheCopyPath() {
        val root = folder.newFolder("links")
        val data = File(root, "reduction").apply { mkdirs() }
        val oldState = File(data, "native-runtime/superagent-beta")
        val oldWork = File(oldState, "work").apply { mkdirs() }
        val newRoot = File(root, "reduction-work")
        val ticketId = "f".repeat(32)
        val oldTask = File(oldWork, "linked-task").apply { mkdirs() }
        File(oldTask, "note.txt").writeText("bytes")
        Files.createSymbolicLink(File(oldTask, "deps").toPath(), File(oldTask, "note.txt").toPath())
        val db = File(oldState, "orchestrator.sqlite")
        Store(JdbcSqliteDatabase(db)).use { it.tickets.save(ticket(ticketId, oldTask.path)) }
        val receipt = File(data, "native-runtime/task-work-migration.json")
        Store(JdbcSqliteDatabase(db)).use { store ->
            TaskWorkMigration(oldState, data, newRoot, receipt, "binding",
                sameVolume = { _, _ -> false }).run(store)
            val moved = File(newRoot, "work/linked-task")
            assertTrue(Files.isSymbolicLink(File(moved, "deps").toPath()))
            assertEquals(File(oldTask, "note.txt").toPath(), Files.readSymbolicLink(File(moved, "deps").toPath()))
            assertEquals("bytes", File(moved, "note.txt").readText())
            assertFalse(oldTask.exists())
            assertEquals("completed", JSONObject(receipt.readText()).getString("status"))
        }
    }

    @Test fun interruptedCopyLeavesAStaleTemporaryThatTheNextPassRemoves() {
        val root = folder.newFolder("cross-volume")
        val data = File(root, "reduction").apply { mkdirs() }
        val oldState = File(data, "native-runtime/superagent-beta")
        val oldWork = File(oldState, "work").apply { mkdirs() }
        val newRoot = File(root, "reduction-work")
        val ticketId = "1".repeat(32)
        val oldTask = File(oldWork, "copy-me").apply { mkdirs() }
        File(oldTask, "note.txt").writeText("bytes")
        val stale = File(newRoot, "work/.migrating-copy-me-stale").apply { mkdirs() }
        File(stale, "half.txt").writeText("half")
        val db = File(oldState, "orchestrator.sqlite")
        Store(JdbcSqliteDatabase(db)).use { it.tickets.save(ticket(ticketId, oldTask.path)) }
        val receipt = File(data, "native-runtime/task-work-migration.json")
        Store(JdbcSqliteDatabase(db)).use { store ->
            TaskWorkMigration(oldState, data, newRoot, receipt, "binding",
                sameVolume = { _, _ -> false }).run(store)
            assertFalse(stale.exists())
            assertEquals("bytes", File(newRoot, "work/copy-me/note.txt").readText())
            assertFalse(oldTask.exists())
            val row = JSONObject(receipt.readText()).getJSONArray("entries")
                .let { rows -> (0 until rows.length()).map { rows.getJSONObject(it) } }
                .first { it.optString("key") == "task:$ticketId" }
            assertEquals("copied-and-removed", row.getString("status"))
        }
    }

    @Test fun anUnwritableReceiptIsObservedAndNeverStopsTheWorkspace() {
        val root = folder.newFolder("receipt")
        val data = File(root, "reduction").apply { mkdirs() }
        val oldState = File(data, "native-runtime/superagent-beta")
        val oldWork = File(oldState, "work").apply { mkdirs() }
        val newRoot = File(root, "reduction-work")
        val ticketId = "2".repeat(32)
        val oldTask = File(oldWork, "finish-me").apply { mkdirs() }
        File(oldTask, "note.txt").writeText("bytes")
        val db = File(oldState, "orchestrator.sqlite")
        Store(JdbcSqliteDatabase(db)).use { it.tickets.save(ticket(ticketId, oldTask.path)) }
        val receipt = File(data, "native-runtime/task-work-migration.json").apply { mkdirs() }
        val observed = mutableListOf<String>()
        Store(JdbcSqliteDatabase(db)).use { store ->
            TaskWorkMigration(oldState, data, newRoot, receipt, "binding", observed::add).run(store)
        }
        assertTrue(observed.any { it.startsWith("task work migration stopped:") })
        // Nothing is recorded, so the next start retries; the old directory stays readable meanwhile.
        assertTrue(oldTask.isDirectory)
        assertEquals("bytes", File(oldTask, "note.txt").readText())
    }
}
