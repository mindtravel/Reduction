package com.mindtravel.reduction.platform.relaysupervisor

import com.mindtravel.reduction.runtime.api.net.LoopbackHosts
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

data class CaptureResult(
    val exitCode: Int,
    val stdout: String,
)

/** Runs a command and captures stdout; injected so the Python probe is unit-testable. */
fun interface RunAndCapture {
    fun run(command: List<String>): CaptureResult
}

object SystemRunAndCapture : RunAndCapture {
    override fun run(command: List<String>): CaptureResult {
        val process = ProcessBuilder(command)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val stdout = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        val exitCode = process.waitFor()
        return CaptureResult(exitCode, stdout)
    }
}

/**
 * Builds the exact argv that `supervise.ps1` passes to the listener and the tunnel.
 * The listener's argv[0] is the Python base executable that `serve.py` must run under.
 */
class RelayCommandBuilder(
    private val config: RelayServiceConfig,
    private val installDir: Path,
    private val systemRoot: Path,
    private val runAndCapture: RunAndCapture = SystemRunAndCapture,
    private val fileExists: (Path) -> Boolean = { Files.isRegularFile(it) },
) {
    fun listenerCommand(runtimePath: String): List<String> {
        val runtime = readJson(Paths.get(runtimePath))
        val python = runtime.optString("Python", "")
        if (python.isBlank()) throw IllegalStateException("Python runtime is unavailable.")

        val probe = runAndCapture.run(
            listOf(python, "-B", "-I", "-c", "import sys; print(sys._base_executable)"),
        )
        if (probe.exitCode != 0) throw IllegalStateException("Python runtime is unavailable.")
        val baseExecutable = probe.stdout.trim()
        if (baseExecutable.isEmpty() || !fileExists(Paths.get(baseExecutable))) {
            throw IllegalStateException("Python runtime is unavailable.")
        }

        val relay = installDir.resolve("public-sync").resolve("serve.py")
        val curl = systemRoot.resolve("System32").resolve("curl.exe")
        return listOf(
            baseExecutable,
            "-B",
            "-u",
            relay.toString(),
            "--curl",
            curl.toString(),
            "--listen-port",
            config.localPort.toString(),
            "--windows-port",
            config.backendPort.toString(),
            "--token-file",
            config.tokenFile,
        )
    }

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

    private fun readJson(file: Path): JSONObject =
        JSONObject(Files.readString(file, StandardCharsets.UTF_8))

    companion object {
        const val REMOTE_FORWARD_PORT = 18_782
    }
}
