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
 * The Linux/WSL sandbox. Bubblewrap binds the whole root read-only and overlays authorized
 * writable folders; authorization is per command mount, so [reconcile] has nothing to apply.
 * The Python supervisor streams the command's own stdout/stderr and returns its exit code; a
 * preparation failure is 125 plus one JSON line on stderr.
 */
class LinuxWorkspaceSandbox(
    private val startProcess: () -> Process,
) : WorkspaceSandbox {
    override fun commandDirectory(hostDirectory: File): String = hostDirectory.path

    override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) = Unit

    override fun run(
        policy: SandboxPolicy,
        argv: List<String>,
        signal: CancelSignal,
        channel: SandboxCardChannel?,
        stillAuthorized: () -> Unit,
    ): SandboxResult = sandbox.run(policy, argv, signal, channel, stillAuthorized)

    private val sandbox = SupervisedSandbox(startProcess, SandboxCards::socket, SandboxWire::linux)
}
