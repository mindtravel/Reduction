package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceFileAccess
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Path

class WorkspaceShellInputsMountsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aBroadRootExcludesApplicationStateAndNarrowerAuthorizedFolders() {
        val home = temporary.newFolder("home").canonicalFile
        val workspace = File(home, "workspace").apply { mkdirs() }
        val bound = temporary.newFolder("broad-bound").canonicalFile
        val appData = File(home, "AppData/Local/Reduction-beta").apply { mkdirs() }
        File(appData, "personal.sqlite3").writeText("private")
        File(home, "visible.txt").writeText("visible")
        val grants = object : WorkspaceDirectoryGrants {
            override var agentDirectories = listOf(
                AgentDirectory(bound.path, true, projectId = "beta"),
                AgentDirectory(workspace.path, true, projectId = "work"),
                AgentDirectory(home.path, true, projectId = "home")
            )
        }
        val paths = mapOf(bound.path to bound, workspace.path to workspace, home.path to home)
        val roots: () -> List<Pair<Path, Boolean>> = {
            listOf(bound.toPath().toRealPath() to true, workspace.toPath().toRealPath() to true,
                home.toPath().toRealPath() to true)
        }
        val policy = WorkspaceFileAccess(paths::getValue, "beta", bound, { grants }, listOf(appData), roots = roots)
        val inputs = WorkspaceShellInputs(workspace, policy, TaskOriginals(File(workspace, "objects"), workspace), JSONObject(),
            workspaces = { listOf("work", "home") })

        val access = inputs.access {}

        val broad = access.additional.single { it.source == home.toPath().toRealPath() }
        val excluded = (0 until broad.excluded.length()).map { broad.excluded.getJSONObject(it).getString("path") }.toSet()
        assertTrue("Application state stays hidden under a broad mount", excluded.contains("AppData/Local/Reduction-beta"))
        assertTrue("A narrower authorized folder is a separate mount, not exposed through the broad one",
            excluded.contains("workspace"))
        assertFalse("Ordinary files of the broad root stay visible", excluded.contains("visible.txt"))
    }

    @Test fun additionalAuthorizedRootsBecomeTheirOwnReadOnlyOrWritableMounts() {
        val primary = temporary.newFolder("primary").canonicalFile
        val readOnly = temporary.newFolder("ro").canonicalFile
        val writable = temporary.newFolder("rw").canonicalFile
        val bound = temporary.newFolder("mount-bound").canonicalFile
        File(readOnly, "hidden").mkdir()
        File(readOnly, ".ssh").mkdir()
        val paths = mapOf(bound.path to bound, primary.path to primary, readOnly.path to readOnly, writable.path to writable)
        val grants = object : WorkspaceDirectoryGrants {
            override var agentDirectories = listOf(
                AgentDirectory(bound.path, true, projectId = "beta"),
                AgentDirectory(primary.path, true, projectId = "work"),
                AgentDirectory(readOnly.path, false, projectId = "ro"),
                AgentDirectory(writable.path, true, projectId = "rw")
            )
        }
        val roots: () -> List<Pair<Path, Boolean>> = {
            listOf(
                bound.toPath().toRealPath() to true,
                primary.toPath().toRealPath() to true,
                readOnly.toPath().toRealPath() to false,
                writable.toPath().toRealPath() to true
            )
        }
        val policy = WorkspaceFileAccess(paths::getValue, "beta", bound, { grants }, emptyList(), roots = roots)
        val inputs = WorkspaceShellInputs(primary, policy, TaskOriginals(File(primary, "objects"), primary), JSONObject(),
            workspaces = { listOf("work", "ro", "rw") })

        val access = inputs.access {}

        assertEquals(listOf("/workspace-also/ro", "/workspace-also/rw"), access.additional.map { it.path })
        assertEquals(listOf(false, true), access.additional.map { it.writable })
        assertEquals(listOf(readOnly.toPath().toRealPath(), writable.toPath().toRealPath()),
            access.additional.map { it.source })
        val readOnlyExcluded = access.additional[0].excluded.let { array ->
            (0 until array.length()).map { array.getJSONObject(it).getString("path") }.toSet()
        }
        assertTrue("Private names stay hidden inside an additional root", readOnlyExcluded.contains(".ssh"))
        assertFalse("Ordinary files of an additional root stay visible", readOnlyExcluded.contains("hidden"))
    }

    @Test fun theTicketsFirstNamedWorkspaceIsWorkspaceAndTheRestAreWorkspaceAlso() {
        val bound = temporary.newFolder("bound").canonicalFile
        val readOnly = temporary.newFolder("named-ro").canonicalFile
        val writable = temporary.newFolder("named-rw").canonicalFile
        val paths = mapOf(bound.path to bound, readOnly.path to readOnly, writable.path to writable)
        val grants = object : WorkspaceDirectoryGrants {
            override var agentDirectories = listOf(
                AgentDirectory(bound.path, true, projectId = "work"),
                AgentDirectory(readOnly.path, false, projectId = "ro"),
                AgentDirectory(writable.path, true, projectId = "rw")
            )
        }
        val roots: () -> List<Pair<Path, Boolean>> = {
            listOf(
                bound.toPath().toRealPath() to true,
                readOnly.toPath().toRealPath() to false,
                writable.toPath().toRealPath() to true
            )
        }
        val policy = WorkspaceFileAccess(paths::getValue, "work", bound, { grants }, emptyList(), roots = roots)
        val inputs = WorkspaceShellInputs(bound, policy, TaskOriginals(File(bound, "objects"), bound), JSONObject(),
            workspaces = { listOf("rw", "ro") })

        val access = inputs.access {}

        assertEquals(writable.toPath().toRealPath(), access.root)
        assertTrue(access.writable)
        assertEquals(listOf("/workspace-also/ro"), access.additional.map { it.path })
        assertEquals(readOnly.toPath().toRealPath(), access.additional.single().source)
        assertFalse(access.additional.single().writable)
    }
}
