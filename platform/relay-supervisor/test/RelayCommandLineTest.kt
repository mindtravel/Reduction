package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Pins the exact argv from `platform/windows/public-sync/supervise.ps1` lines 93 and 100.
 * Any missing escape flag or `-o` option would silently weaken the tunnel, so this test
 * fails on any ordering or value difference. `NUL` stays literal off Windows because this
 * is an argv comparison, not a real ssh run.
 */
class RelayCommandLineTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val config = RelayServiceConfig(
        settings = RelaySettings(),
        host = "relay.example",
        port = 2222,
        localPort = 18_781,
        backendPort = 8_780,
        interfaceAlias = "Ethernet",
        identityFile = "C:\\keys\\relay",
        tokenFile = "C:\\Reduction\\token.json",
        knownHostsFile = "C:\\Reduction\\known_hosts",
    )

    private val systemRoot = Paths.get("/windows")
    private val baseExecutable = "/usr/bin/python3.11"

    private fun builder(install: java.nio.file.Path) = RelayCommandBuilder(
        config = config,
        installDir = install,
        systemRoot = systemRoot,
        runAndCapture = RunAndCapture { CaptureResult(0, "$baseExecutable\n") },
        fileExists = { it.toString() == baseExecutable },
    )

    @Test
    fun `listener argv matches supervise ps1 line 93`() {
        val install = temporary.newFolder("argv-listener").toPath()
        val runtime = install.resolve("installation.json")
        Files.writeString(runtime, "{\"Python\":\"/usr/bin/python3\"}", StandardCharsets.UTF_8)

        val expected = listOf(
            baseExecutable,
            "-B",
            "-u",
            install.resolve("public-sync").resolve("serve.py").toString(),
            "--curl",
            systemRoot.resolve("System32").resolve("curl.exe").toString(),
            "--listen-port",
            "18781",
            "--windows-port",
            "8780",
            "--token-file",
            "C:\\Reduction\\token.json",
        )

        assertEquals(expected, builder(install).listenerCommand(runtime.toString()))
    }

    @Test
    fun `tunnel argv matches supervise ps1 line 100`() {
        val install = temporary.newFolder("argv-tunnel").toPath()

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
            "127.0.0.1:18782:127.0.0.1:18781",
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

        assertEquals(expected, builder(install).tunnelCommand("192.0.2.10"))
    }
}
