package com.mindtravel.reduction.app.desktopsuperagent.superagent

import java.io.File
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceTaskCountsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun database(name: String): File {
        val database = File(folder.root, name)
        DriverManager.getConnection("jdbc:sqlite:" + database.absolutePath).use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TABLE ticket(value TEXT NOT NULL, " +
                    "open INTEGER AS (CASE WHEN json_extract(value, '$.ended') IS NULL THEN 1 END))")
            }
        }
        return database
    }

    private fun File.insertTickets(values: List<String>) {
        DriverManager.getConnection("jdbc:sqlite:" + absolutePath).use { connection ->
            connection.prepareStatement("INSERT INTO ticket(value) VALUES(?)").use { insert ->
                for (value in values) { insert.setString(1, value); insert.executeUpdate() }
            }
        }
    }

    private fun allCounts(counts: org.json.JSONObject) =
        listOf("succeeded", "inProgress", "waiting", "interrupted").map(counts::getInt)

    @Test fun unopenedWorkspaceHasZeroTasksWithoutCreatingItsDatabase() {
        val database = File(folder.root, "unopened/orchestrator.sqlite")
        val facts = workspaceTaskFacts(database)
        assertEquals(listOf(0, 0, 0, 0), allCounts(facts.getJSONObject("taskCounts")))
        assertEquals(0, facts.getJSONArray("waiting").length())
        assertFalse(database.parentFile.exists())
    }

    @Test fun missingTicketTableHasZeroTasks() {
        val database = File(folder.root, "empty.sqlite")
        DriverManager.getConnection("jdbc:sqlite:" + database.absolutePath).use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE other(value TEXT NOT NULL)") }
        }
        val facts = workspaceTaskFacts(database)
        assertEquals(listOf(0, 0, 0, 0), allCounts(facts.getJSONObject("taskCounts")))
        assertEquals(0, facts.getJSONArray("waiting").length())
    }

    @Test fun separatesWaitingFromInterruptedUsingTheSameOpenAttentionAsTheInbox() {
        val database = database("report #1.sqlite")
        database.insertTickets(listOf(
            """{"assignments":[{"state":"pending"}]}""",
            """{"assignments":[{"report":{"state":"failed"}},{"state":"running"}]}""",
            """{"assignments":[{"report":{"state":"failed"}}]}""",
            """{"assignments":[{"report":{"state":"blocked"}}]}""",
            """{"ended":{"outcome":"dropped"}}""",
            """{"ended":{"outcome":"completed"},"assignments":[{"report":{"state":"failed"}}]}""",
            """{"ended":{"outcome":"merged"}}""",
            """{"id":"w1","attention":{"question":"Which file?"},"assignments":[{"report":{"state":"blocked"}}]}""",
            """{"ended":{"outcome":"dropped"},"attention":{"question":"stale"}}""",
            """{"ended":{"outcome":"completed"},"attention":{"question":"stale"}}""",
            """{"id":"w2","attention":{"question":"asked"},"assignments":[{"state":"running"}]}""",
            """{"attention":null,"assignments":[{"report":{"state":"blocked"}}]}""",
            """{"assignments":[{"state":"ended","report":{"state":"failed"}},{"state":"ended","report":{"state":"failed"}},{"state":"ended","report":{"state":"failed"}},{"state":"running"}]}""",
            """{"assignments":[{"state":"ended","report":{"state":"failed"}},{"state":"ended","report":{"state":"failed"}},{"state":"ended","report":{"state":"failed"}},{"state":"running","report":null}]}""",
            """{"assignments":[{"state":"ended","report":{"state":"failed"}},{"state":"ended","report":{"state":"failed"}},{"state":"ended","report":{"state":"failed"}},{"state":"running","report":{"state":"progress"}}]}""",
            """{"ended":{"at":"2026-01-01T00:00:00Z","by":"human","outcome":"stopped"}}"""
        ))
        repeat(74) { database.insertTickets(listOf("""{"assignments":[{"state":"pending"}]}""")) }
        val facts = workspaceTaskFacts(database)
        val counts = facts.getJSONObject("taskCounts")
        assertEquals(3, counts.getInt("succeeded"))
        assertEquals(79, counts.getInt("inProgress"))
        assertEquals(2, counts.getInt("waiting"))
        assertEquals(6, counts.getInt("interrupted"))
        assertEquals(counts.getInt("waiting"), facts.getJSONArray("waiting").length())
    }

    @Test fun fourthAssignmentRunningWithoutReportIgnoresTheEarlierFailures() {
        val database = database("fourth.sqlite")
        database.insertTickets(listOf(
            """{"assignments":[{"state":"ended","report":{"state":"failed"}},{"state":"ended","report":{"state":"failed"}},{"state":"ended","report":{"state":"failed"}},{"state":"running"}]}"""
        ))
        val counts = workspaceTaskFacts(database).getJSONObject("taskCounts")
        assertEquals(0, counts.getInt("interrupted"))
        assertEquals(1, counts.getInt("inProgress"))
    }

    @Test fun unopenedWorkspaceHasNoWaitingList() {
        val database = File(folder.root, "unopened/orchestrator.sqlite")
        val facts = workspaceTaskFacts(database)
        assertEquals(0, facts.getJSONArray("waiting").length())
        assertEquals(0, facts.getJSONObject("taskCounts").getInt("waiting"))
        assertFalse(database.parentFile.exists())
    }

    @Test fun waitingListMatchesTheWaitingCountAndSkipsEndedTickets() {
        val database = database("waiting.sqlite")
        database.insertTickets(listOf(
            """{"id":"t1","title":"第一件","attention":{"question":"问题一"},"assignments":[{"state":"pending"}]}""",
            """{"id":"t2","title":"第二件","attention":{"question":"问题二"},"assignments":[{"state":"pending"}]}""",
            """{"id":"t3","title":"已结束","attention":{"question":"不该出现"},"ended":{"outcome":"completed"}}""",
            """{"id":"t4","title":"没有提问","assignments":[{"state":"pending"}]}"""
        ))
        val facts = workspaceTaskFacts(database)
        val counts = facts.getJSONObject("taskCounts")
        val waiting = facts.getJSONArray("waiting")
        assertEquals(counts.getInt("waiting"), waiting.length())
        assertEquals(2, waiting.length())
        assertEquals(listOf("t1", "t2"), (0 until waiting.length()).map { waiting.getJSONObject(it).getString("ticket_id") })
        assertEquals("第一件", waiting.getJSONObject(0).getString("title"))
        assertEquals("问题一", waiting.getJSONObject(0).getString("question"))
        assertEquals("ticket/t1/attention", waiting.getJSONObject(0).getString("read"))
    }

    @Test fun longQuestionKeepsItsFullLengthForTheExistingAttentionPage() {
        val database = database("long-question.sqlite")
        val question = "长".repeat(240)
        database.insertTickets(listOf(
            """{"id":"long","title":"长问题","attention":{"question":"$question"},"assignments":[{"state":"pending"}]}"""
        ))
        val waiting = workspaceTaskFacts(database).getJSONArray("waiting")
        assertEquals(1, waiting.length())
        assertEquals(question.length, waiting.getJSONObject(0).getInt("chars"))
        assertTrue(waiting.getJSONObject(0).getString("question").length <= 160)
        assertEquals("ticket/long/attention", waiting.getJSONObject(0).getString("read"))
    }
}
