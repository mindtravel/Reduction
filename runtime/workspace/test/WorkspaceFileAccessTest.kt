package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
            override var agentDirectories = listOf(AgentDirectory("bound", WorkspacePermission.WRITE, projectId = "work"))
        }
        val roots = mapOf("bound" to first, "other" to other)
        val original = WorkspaceFileAccess(roots::getValue, "work", first, { grants }, listOf(privateRoot),
            roots = { listOf(first.toPath().toRealPath() to true) },
            bindingRoots = { grants.agentDirectories.map { roots.getValue(it.path).toPath().toRealPath() to it.writable } })
        val separate = WorkspaceFileAccess({ second }, "work", second, { grants }, emptyList(),
            roots = { listOf(second.toPath().toRealPath() to true) })

        assertEquals(source, original.requireFile(File("file")))
        assertEquals(mirror, separate.requireFile(File("file")))
        val privateFile = File(privateRoot, "sealed").apply { writeText("sealed") }
        assertThrows(ToolProblem::class.java) { original.requireSnapshotFile(privateFile) }

        val initialShell = original.shellBinding()
        grants.agentDirectories = grants.agentDirectories + AgentDirectory("other", WorkspacePermission.READ, projectId = "second")
        assertThrows(ToolProblem::class.java) { initialShell.check() }
        assertThrows(ToolProblem::class.java) { original.requireSnapshotFile(File(other, "missing-original")) }
        grants.agentDirectories = emptyList()
        assertThrows(ToolProblem::class.java) { original.requireFile(source) }
        assertThrows(ToolProblem::class.java) { separate.requireFile(mirror) }
    }

    @Test fun everyAuthorizedRootIsReadableAndOnlyWritableRootsAcceptWrites() {
        val writableRoot = temporary.newFolder("writable").canonicalFile
        val readOnlyRoot = temporary.newFolder("read-only").canonicalFile
        val writableFile = File(writableRoot, "a.txt").apply { writeText("a") }
        val readOnlyFile = File(readOnlyRoot, "b.txt").apply { writeText("b") }
        val paths = mapOf(writableRoot.path to writableRoot, readOnlyRoot.path to readOnlyRoot)
        val grants = object : WorkspaceDirectoryGrants {
            override var agentDirectories = listOf(
                AgentDirectory(writableRoot.path, WorkspacePermission.WRITE, projectId = "work"),
                AgentDirectory(readOnlyRoot.path, WorkspacePermission.READ, projectId = "study")
            )
        }
        var roots = listOf(
            writableRoot.toPath().toRealPath() to true,
            readOnlyRoot.toPath().toRealPath() to false
        )
        val access = WorkspaceFileAccess(paths::getValue, "work", writableRoot, { grants }, emptyList(), roots = { roots })

        assertEquals(writableFile, access.requireFile(writableFile))
        assertEquals(readOnlyFile, access.requireFile(readOnlyFile))
        assertEquals(writableFile, access.requireWritable(writableFile))
        assertThrows(ToolProblem::class.java) { access.requireWritable(readOnlyFile) }
        assertEquals(listOf(true, false), access.shellBinding().mounts.map { it.writable })

        // A writable flip, an added root and a removed root all invalidate the binding.
        val shell = access.shellBinding()
        roots = listOf(
            writableRoot.toPath().toRealPath() to true,
            readOnlyRoot.toPath().toRealPath() to true
        )
        assertThrows(ToolProblem::class.java) { shell.check() }
        assertThrows(ToolProblem::class.java) { access.requireFile(writableFile) }

        roots = listOf(writableRoot.toPath().toRealPath() to true)
        assertThrows(ToolProblem::class.java) { access.requireFile(writableFile) }

        roots = listOf(
            writableRoot.toPath().toRealPath() to true,
            readOnlyRoot.toPath().toRealPath() to false
        )
        assertEquals(readOnlyFile, access.requireFile(readOnlyFile))
    }

    @Test fun aLiveRootBelowAWholeProtectedDirectoryIsOpenedWhileItsSiblingStaysHidden() {
        val data = temporary.newFolder("data").canonicalFile
        val draft = File(data, "work/task").apply { mkdirs() }.canonicalFile
        val own = File(draft, "own.txt").apply { writeText("own") }
        val secret = File(data, "internal.json").apply { writeText("secret") }
        val grants = object : WorkspaceDirectoryGrants {
            override var agentDirectories = listOf(AgentDirectory(draft.path, WorkspacePermission.WRITE, projectId = "work"))
        }
        val access = WorkspaceFileAccess({ draft }, "work", draft, { grants }, listOf(data),
            roots = { listOf(draft.toPath().toRealPath() to true) })

        assertEquals(own, access.requireFile(own))
        assertEquals(own, access.requireWritable(own))
        assertThrows(ToolProblem::class.java) { access.requireFile(secret) }
    }

    @Test fun aNestedAuthorizedRootIsReachedOnlyThroughItsOwnRoot() {
        val outer = temporary.newFolder("outer").canonicalFile
        val inner = File(outer, "inner").apply { mkdir() }.canonicalFile
        val innerFile = File(inner, "secret.txt").apply { writeText("secret") }
        val paths = mapOf(outer.path to outer, inner.path to inner)
        val grants = object : WorkspaceDirectoryGrants {
            override var agentDirectories = listOf(
                AgentDirectory(outer.path, WorkspacePermission.WRITE, projectId = "outer"),
                AgentDirectory(inner.path, WorkspacePermission.WRITE, projectId = "inner")
            )
        }
        val roots = listOf(outer.toPath().toRealPath() to true, inner.toPath().toRealPath() to true)
        val access = WorkspaceFileAccess(paths::getValue, "outer", outer, { grants }, emptyList(), roots = { roots })

        assertEquals(innerFile, access.requireFile(innerFile))
        assertEquals(innerFile, access.requireWritable(innerFile))
        val outerMount = access.shellBinding().mounts.single { it.path == outer.toPath().toRealPath() }
        assertTrue(outerMount.excluded.any { innerFile.toPath().startsWith(it) })

        // The outer root alone cannot reach the nested workspace, exactly as the single-root path does.
        val outerOnly = WorkspaceFileAccess(paths::getValue, "outer", outer, { grants }, emptyList(),
            roots = { listOf(outer.toPath().toRealPath() to true) })
        assertThrows(ToolProblem::class.java) { outerOnly.requireFile(innerFile) }
    }

    @Test fun readAllCarriesEachRootWritableFlagAndNestedExclusion() {
        val outer = temporary.newFolder("all-outer").canonicalFile
        val inner = File(outer, "all-inner").apply { mkdir() }.canonicalFile
        val sibling = temporary.newFolder("all-sibling").canonicalFile
        val paths = mapOf(outer.path to outer, inner.path to inner, sibling.path to sibling)
        val grants = object : WorkspaceDirectoryGrants {
            override var agentDirectories = listOf(
                AgentDirectory(outer.path, WorkspacePermission.WRITE, projectId = "outer"),
                AgentDirectory(inner.path, WorkspacePermission.READ, projectId = "inner"),
                AgentDirectory(sibling.path, WorkspacePermission.WRITE, projectId = "sibling")
            )
        }
        val all = WorkspaceAccess.readAll(grants, paths::getValue)
        assertEquals(setOf(outer.path, inner.path, sibling.path), all.map { it.root }.toSet())
        assertTrue(all.single { it.root == outer.path }.excluded.contains(inner.path))
        assertTrue(all.single { it.root == inner.path }.excluded.isEmpty())
        assertEquals(false, all.single { it.root == inner.path }.writable)
        assertEquals(true, all.single { it.root == sibling.path }.writable)
    }
}
