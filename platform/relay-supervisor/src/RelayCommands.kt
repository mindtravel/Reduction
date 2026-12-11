package com.mindtravel.reduction.platform.relaysupervisor

import com.mindtravel.reduction.runtime.api.net.LoopbackHosts
import java.nio.file.Path

/**
 * Builds the exact argv for the one process the supervisor keeps alive: an SSH tunnel that
 * exposes the desktop's dedicated relay entry on the server's loopback.
 */
class RelayCommandBuilder(
    private val config: RelayServiceConfig,
    private val systemRoot: Path,
) {
    fun tunnelCommand(sourceAddress: String): List<String> {
        val ssh = systemRoot.resolve("System32").resolve("OpenSSH").resolve("ssh.exe")
        val loopback = LoopbackHosts.ipv4
        val forward = "$loopback:$REMOTE_FORWARD_PORT:$loopback:${config.localPort}"
        return listOf(
            ssh.toString(),
            "-F",
            "NUL",
            "-N",
            "-T",
            "-b",
            sourceAddress,
            "-p",
            config.port.toString(),
            "-i",
            config.identityFile,
            "-R",
            forward,
            "-o",
            "BatchMode=yes",
            "-o",
            "IdentitiesOnly=yes",
            "-o",
            "StrictHostKeyChecking=yes",
            "-o",
            "UserKnownHostsFile=${config.knownHostsFile}",
            "-o",
            "ExitOnForwardFailure=yes",
            "-o",
            "ConnectTimeout=8",
            "-o",
            "ServerAliveInterval=15",
            "-o",
            "ServerAliveCountMax=3",
            "reduction-sync@${config.host}",
        )
    }

    companion object {
        const val REMOTE_FORWARD_PORT = 18_782
    }
}
