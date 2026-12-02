package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceFileAccessTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun fileAndShellAccessRecheckTheInjectedBinding() {
        val first = temporary.newFolder("first").canonicalFile
        val second = temporary.newFolder("second").canonicalFile
        val privateRoot = File(first, "private").apply { mkdir() }
        val other = File(first, "nested").apply { mkdir() }
        val source = File(first, "file").apply { writeText("original") }
        val mirror = File(second, "file").apply { writeText("mirror") }
        val grants = object : WorkspaceDirectoryGrants {
            override var agentDirectories = listOf(AgentDirectory("bound", true, projectId = "work"))
        }
        val roots = mapOf("bound" to first, "other" to other)
        val original = WorkspaceFileAccess(roots::getValue, "work", first, { grants }, listOf(privateRoot))
        val separate = WorkspaceFileAccess({ second }, "work", second, { grants }, emptyList())

        assertEquals(source, original.requireFile(File("file")))
        assertEquals(mirror, separate.requireFile(File("file")))
        val privateFile = File(privateRoot, "sealed").apply { writeText("sealed") }
        assertThrows(ToolProblem::class.java) { original.requireSnapshotFile(privateFile) }

        val initialShell = original.shellBinding()
        grants.agentDirectories = grants.agentDirectories + AgentDirectory("other", false, projectId = "second")
        assertThrows(ToolProblem::class.java) { initialShell.check() }
        assertThrows(ToolProblem::class.java) { original.requireSnapshotFile(File(other, "missing-original")) }
        grants.agentDirectories = emptyList()
        assertThrows(ToolProblem::class.java) { original.requireFile(source) }
        assertThrows(ToolProblem::class.java) { separate.requireFile(mirror) }
    }
}
