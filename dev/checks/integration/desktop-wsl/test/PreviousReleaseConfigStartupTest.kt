package com.mindtravel.reduction.checks.desktopwsl

import java.io.File
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Starts the real desktop entry against a committed 1.0.159 config directory. */
class PreviousReleaseConfigStartupTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun repositoryRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    private fun previousReleaseWorkflow(): File {
        val url = javaClass.getResource("/previous-release-config/1.0.159/workflow")
            ?: error("Missing committed previous-release workflow fixture")
        return File(url.toURI())
    }

    private fun absoluteClasspath(): String {
        val workingDirectory = File(System.getProperty("user.dir")).absoluteFile
        return System.getProperty("java.class.path").split(File.pathSeparator).joinToString(File.pathSeparator) { entry ->
            val file = File(entry)
            if (file.isAbsolute) file.path else File(workingDirectory, entry).path
        }
    }

    @Test
    fun aPreviousReleaseConfigReachesReady() {
        val config = temporary.newFolder("previous-release-config")
        previousReleaseWorkflow().copyRecursively(File(config, "workflow"))
        val data = temporary.newFolder("data")
        val tools = temporary.newFolder("tools")
        val home = temporary.newFolder("home")
        val root = repositoryRoot()
        val port = ServerSocket(0).use { it.localPort }
        val java = File(System.getProperty("java.home"), "bin/java").takeIf(File::isFile)
            ?: File(System.getProperty("java.home"), "bin/java.exe")
        val process = ProcessBuilder(java.path, "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
            "-Duser.home=" + home.absolutePath, "-cp", absoluteClasspath(),
            "com.mindtravel.reduction.app.desktophost.DesktopEntryKt", port.toString())
            .directory(root)
            .redirectErrorStream(true)
            .apply {
                environment()["REDUCTION_CONFIG_DIR"] = config.absolutePath
                environment()["REDUCTION_DATA_DIR"] = data.absolutePath
                environment()["REDUCTION_TOOLS_DIR"] = tools.absolutePath
                environment()["REDUCTION_ROOT"] = root.absolutePath
                environment().remove("REDUCTION_CHANNEL")
            }.start()
        val lines = LinkedBlockingQueue<String>()
        val reader = Thread {
            process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                lines.put(line)
            }
        }.apply { isDaemon = true; start() }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            var ready = false
            while (!ready && System.nanoTime() < deadline) {
                val line = lines.poll(500, TimeUnit.MILLISECONDS) ?: continue
                if (line.contains("Reduction 已启动")) ready = true
                if (!process.isAlive && lines.isEmpty()) break
            }
            if (!ready) {
                val remaining = mutableListOf<String>()
                while (true) {
                    val line = lines.poll() ?: break
                    remaining += line
                }
                fail("Desktop did not reach ready with a 1.0.159 config. output:\n" +
                    remaining.takeLast(80).joinToString("\n"))
            }
            assertTrue(ready)
        } finally {
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
            reader.interrupt()
        }
    }
}
