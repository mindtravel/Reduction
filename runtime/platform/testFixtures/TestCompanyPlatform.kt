package com.mindtravel.reduction.runtime.platform

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.workspace.SandboxCards
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.SandboxResult
import com.mindtravel.reduction.runtime.workspace.SandboxWire
import com.mindtravel.reduction.runtime.workspace.SupervisedSandbox
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import java.io.File

/**
 * The one company-platform double: local paths map to the same file, cards are one page, and both
 * the workspace sandbox and python fail unless the test supplies them.
 */
open class TestCompanyPlatform(
    protected val root: File,
    override val windows: Boolean = false,
    private val sandbox: WorkspaceSandbox = errorSandbox(),
    private val pythonProcess: (String, Boolean) -> Process =
        { _, _ -> error("no python in this test") },
) : CompanyPlatform {
    override val configDir: File = File(root, "config").apply { mkdirs() }
    override fun localPath(path: String) = File(path)
    override fun gitVerification(root: String, writable: Boolean, config: List<String>) = emptyList<String>()
    override val cardProgramDirectory: File get() = File(root, "program")
    override val cardPageSlicer: CardPageSlicer = object : CardPageSlicer {
        override fun pageCount(file: File) = 1
        override fun slice(file: File, page: Int, heightPx: Int): ByteArray? =
            if (page == 1) file.readBytes() else null
    }
    override fun python(script: String, useConfiguredReader: Boolean): Process =
        pythonProcess(script, useConfiguredReader)
    override fun copyCardExport(file: File, usePublishedFile: Boolean) = false
    override fun openFolder(folder: File) = Unit
    override fun workspaceSandbox(): WorkspaceSandbox = sandbox

    companion object {
        fun errorSandbox(): WorkspaceSandbox = object : WorkspaceSandbox {
            override val readsRestricted = true
            override fun commandDirectory(hostDirectory: File) = "/workspace"
            override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) = Unit
            override fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
                             channel: com.mindtravel.reduction.runtime.workspace.SandboxCardChannel?,
                             stillAuthorized: () -> Unit): SandboxResult =
                error("no workspace sandbox in this test")
        }

        /** A sandbox that runs [start] and speaks the Linux wire format, for tests that fake a process. */
        fun processSandbox(start: () -> Process): WorkspaceSandbox = LinuxTestSandbox(
            SupervisedSandbox(start, SandboxCards::socket, SandboxWire::linux))

        private class LinuxTestSandbox(private val delegate: SupervisedSandbox) : WorkspaceSandbox {
            override val readsRestricted = true
            override fun commandDirectory(hostDirectory: File) = "/workspace"
            override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) = Unit
            override fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
                             channel: com.mindtravel.reduction.runtime.workspace.SandboxCardChannel?,
                             stillAuthorized: () -> Unit): SandboxResult =
                delegate.run(policy, argv, signal, channel, stillAuthorized)
        }
    }
}
