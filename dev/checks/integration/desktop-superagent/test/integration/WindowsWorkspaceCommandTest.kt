package com.mindtravel.reduction.checks.desktopsuperagent.integration

import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceCommandRunner

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.runtime.platform.CompanyPlatform

import com.mindtravel.reduction.runtime.platform.executionFile

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandMount

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess


import com.mindtravel.reduction.checks.desktopsuperagent.host.CompanyTestPlatform

import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentWorkspaceCommands

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor

class WindowsWorkspaceCommandTest {
    @get:Rule val temporary = TemporaryFolder()

    private val windows = object : CompanyPlatform by CompanyTestPlatform(DesktopRuntime.company) {
        override val windows = true
        override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> =
            error("Native Windows path resolution and workspace commands cannot launch Linux")
    }

    @Test fun windowsPathsRequireLocalDriveAuthority() {
        assertEquals(File("D:/projects"), windows.executionFile("/mnt/d/projects"))
        assertEquals(File("D:/"), windows.executionFile("\\mnt\\d"))
        assertEquals(File("D:/项目"), windows.executionFile("D:/项目"))
        for (invalid in listOf("/home/private", "/mnt/d/../c/private", "\\\\server\\share", "D:relative")) {
            assertThrows(IllegalArgumentException::class.java) { windows.executionFile(invalid) }
        }
    }

    @Test fun nativeVerifyUsesGitAndRejectsLocalCredentials() {
        assumeTrue("needs a Windows host: native drive-letter workspace paths and the Windows Git verification runner",
            File.separatorChar == '\\')
        assumeTrue("needs Git for Windows", windows.gitAvailable)
        val root = temporary.newFolder("工作区").canonicalFile
        val ticket = File(root, "ticket").apply { mkdir() }
        val receipts = mutableListOf<WorkspaceCommandResult>()
        val commands = SuperAgentWorkspaceCommands(Executor { it.run() },
            { WorkspaceCommandAccess(listOf(WorkspaceCommandMount(root, true)), emptyList(), checkCurrent = {}) },
            { receipts += it }, windows, workspaceCommandRunner(windows), workspaceRoot = root)
        commands.verifyDirectory(ticket.path, CancelSignal()).toCompletableFuture().join()
        assertTrue(File(root, ".git/HEAD").isFile)
        assertTrue(File(ticket, ".git/HEAD").isFile)
        File(ticket, ".git/config").appendText("\n[credential]\n helper = sample\n")
        val failure = assertThrows(CompletionException::class.java) {
            commands.verifyDirectory(ticket.path, CancelSignal()).toCompletableFuture().join()
        }
        assertTrue(failure.cause?.message.orEmpty().contains("credential.helper"))
        assertEquals(listOf(1, 0), receipts.map { it.exitCode })
        assertTrue(receipts.all { it.processTreeExited && it.observedPids.isNotEmpty() })
    }

    @Test fun nativeVerifyWithoutGitLeavesTheTicketWithoutARepository() {
        assumeTrue("needs a Windows host without Git for Windows",
            File.separatorChar == '\\' && !windows.gitAvailable)
        val root = temporary.newFolder("工作区").canonicalFile
        val ticket = File(root, "ticket").apply { mkdir() }
        val receipts = mutableListOf<WorkspaceCommandResult>()
        val commands = SuperAgentWorkspaceCommands(Executor { it.run() },
            { WorkspaceCommandAccess(listOf(WorkspaceCommandMount(root, true)), emptyList(), checkCurrent = {}) },
            { receipts += it }, windows, workspaceCommandRunner(windows), workspaceRoot = root)
        commands.verifyDirectory(ticket.path, CancelSignal()).toCompletableFuture().join()
        assertFalse(File(root, ".git").exists())
        assertFalse(File(ticket, ".git").exists())
        assertTrue(receipts.isEmpty())
    }
}

