package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Paths

/**
 * Pins the exact SSH argv. Any missing escape flag or `-o` option would silently weaken the
 * tunnel, so this test fails on any ordering or value difference. `NUL` stays literal off
 * Windows because this is an argv comparison, not a real ssh run.
 */
class RelayCommandLineTest {
    private val config = RelayServiceConfig(
        settings = RelaySettings(),
        host = "relay.example",
        port = 2222,
        localPort = 8_781,
        backendPort = 8_780,
        interfaceAlias = "Ethernet",
        identityFile = "C:\\keys\\relay",
        tokenFile = "C:\\Reduction\\token.json",
        knownHostsFile = "C:\\Reduction\\known_hosts",
    )

    private val systemRoot = Paths.get("/windows")

    private fun builder() = RelayCommandBuilder(config = config, systemRoot = systemRoot)

    @Test
    fun `tunnel argv forwards the server loopback to the desktop relay entry`() {
        val expected = listOf(
            systemRoot.resolve("System32").resolve("OpenSSH").resolve("ssh.exe").toString(),
            "-F",
            "NUL",
            "-N",
            "-T",
            "-b",
            "192.0.2.10",
            "-p",
            "2222",
            "-i",
            "C:\\keys\\relay",
            "-R",
            "127.0.0.1:18782:127.0.0.1:8781",
            "-o",
            "BatchMode=yes",
            "-o",
            "IdentitiesOnly=yes",
            "-o",
            "StrictHostKeyChecking=yes",
            "-o",
            "UserKnownHostsFile=C:\\Reduction\\known_hosts",
            "-o",
            "ExitOnForwardFailure=yes",
            "-o",
            "ConnectTimeout=8",
            "-o",
            "ServerAliveInterval=15",
            "-o",
            "ServerAliveCountMax=3",
            "reduction-sync@relay.example",
        )

        assertEquals(expected, builder().tunnelCommand("192.0.2.10"))
    }
}
