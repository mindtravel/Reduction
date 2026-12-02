package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.app.superagent.workspaceHasOpenAttention
import com.mindtravel.reduction.app.superagent.workspaceTaskCounts

import java.io.File
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceTaskCountsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun unopenedWorkspaceHasZeroTasksWithoutCreatingItsDatabase() {
        val database = File(folder.root, "unopened/orchestrator.sqlite")
        val counts = workspaceTaskCounts(database)
        assertFalse(workspaceHasOpenAttention(database))
        assertEquals(listOf(0, 0, 0), listOf("succeeded", "inProgress", "interrupted").map(counts::getInt))
        assertFalse(database.parentFile.exists())
    }

    @Test fun countsAllTicketsOnceUsingTheirLatestAssignmentAndFinalOutcome() {
        val database = File(folder.root, "report #1.sqlite")
        DriverManager.getConnection("jdbc:sqlite:" + database.absolutePath).use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE ticket(value TEXT NOT NULL)") }
            connection.prepareStatement("INSERT INTO ticket VALUES(?)").use { insert ->
                fun add(value: String) { insert.setString(1, value); insert.executeUpdate() }
                repeat(75) { add("""{"assignments":[{"state":"pending"}]}""") }
                add("""{"assignments":[{"report":{"state":"failed"}},{"state":"running"}]}""")
                add("""{"assignments":[{"report":{"state":"failed"}}]}""")
                add("""{"assignments":[{"report":{"state":"blocked"}}]}""")
                add("""{"ended":{"outcome":"dropped"}}""")
                add("""{"ended":{"outcome":"completed"},"assignments":[{"report":{"state":"failed"}}]}""")
                add("""{"ended":{"outcome":"merged"}}""")
            }
        }
        val counts = workspaceTaskCounts(database)
        assertEquals(2, counts.getInt("succeeded"))
        assertEquals(76, counts.getInt("inProgress"))
        assertEquals(3, counts.getInt("interrupted"))
    }
}
