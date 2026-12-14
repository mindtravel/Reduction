package com.mindtravel.reduction.platform.wsl

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxCards
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.SandboxResult
import com.mindtravel.reduction.runtime.workspace.SandboxWire
import com.mindtravel.reduction.runtime.workspace.SupervisedSandbox
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import java.io.File

/**
 * The Linux/WSL sandbox. Bubblewrap binds the whole root read-only, hides the application's own
 * protected roots, and overlays authorized writable folders; authorization is per command mount, so
 * [reconcile] only records the shared protected-root list.
 * The Python supervisor streams the command's own stdout/stderr and returns its exit code; a
 * preparation failure is 125 plus one JSON line on stderr.
 */
class LinuxWorkspaceSandbox(
    private val startProcess: () -> Process,
) : WorkspaceSandbox {
    override fun commandDirectory(hostDirectory: File): String = hostDirectory.path

    @Volatile private var protectedRoots: List<File> = emptyList()

    override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) {
        this.protectedRoots = protectedRoots.map { it.canonicalFile }.distinct()
    }

    override fun run(
        policy: SandboxPolicy,
        argv: List<String>,
        signal: CancelSignal,
        channel: SandboxCardChannel?,
        stillAuthorized: () -> Unit,
    ): SandboxResult {
        val hidden = (policy.hiddenRoots + protectedRoots).map { it.canonicalFile }.distinct()
        return sandbox.run(policy.copy(hiddenRoots = hidden), argv, signal, channel, stillAuthorized)
    }

    private val sandbox = SupervisedSandbox(startProcess, SandboxCards::socket, SandboxWire::linux)
}
