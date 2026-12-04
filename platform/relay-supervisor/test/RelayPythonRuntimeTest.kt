package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class RelayPythonRuntimeTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val config = RelayServiceConfig(
        settings = RelaySettings(),
        host = "relay.example",
        port = 2222,
        localPort = 18_781,
        backendPort = 8_780,
        interfaceAlias = "Ethernet",
        identityFile = "id",
        tokenFile = "token.json",
        knownHostsFile = "known_hosts",
    )

    private val python = "/opt/python/bin/python3"
    private val baseExecutable = "/opt/python/bin/python3.11"

    private fun runtimeFile(install: Path): Path {
        val runtime = install.resolve("installation.json")
        Files.writeString(runtime, "{\"Python\":\"$python\"}", StandardCharsets.UTF_8)
        return runtime
    }

    @Test
    fun `successful probe launches serve py with the reported base executable`() {
        val install = temporary.newFolder("python-ok").toPath()
        val runtime = runtimeFile(install)
        val commands = mutableListOf<List<String>>()
        val builder = RelayCommandBuilder(
            config = config,
            installDir = install,
            systemRoot = Paths.get("/windows"),
            runAndCapture = RunAndCapture { command ->
                commands += command
                CaptureResult(0, "$baseExecutable\n")
            },
            fileExists = { it.toString() == baseExecutable },
        )

        val listener = builder.listenerCommand(runtime.toString())

        assertEquals(
            listOf(python, "-B", "-I", "-c", "import sys; print(sys._base_executable)"),
            commands.single(),
        )
        assertEquals(baseExecutable, listener.first())
    }

    @Test
    fun `non-zero probe exit fails with Python runtime is unavailable`() {
        val install = temporary.newFolder("python-exit").toPath()
        val runtime = runtimeFile(install)
        val builder = RelayCommandBuilder(
            config = config,
            installDir = install,
            systemRoot = Paths.get("/windows"),
            runAndCapture = { CaptureResult(1, "") },
            fileExists = { true },
        )

        val error = assertThrows(IllegalStateException::class.java) {
            builder.listenerCommand(runtime.toString())
        }
        assertTrue(error.message!!.contains("Python runtime is unavailable"))
    }

    @Test
    fun `reported base executable that does not exist fails with Python runtime is unavailable`() {
        val install = temporary.newFolder("python-missing").toPath()
        val runtime = runtimeFile(install)
        val builder = RelayCommandBuilder(
            config = config,
            installDir = install,
            systemRoot = Paths.get("/windows"),
            runAndCapture = { CaptureResult(0, "/nonexistent/python\n") },
            fileExists = { false },
        )

        val error = assertThrows(IllegalStateException::class.java) {
            builder.listenerCommand(runtime.toString())
        }
        assertTrue(error.message!!.contains("Python runtime is unavailable"))
    }
}
