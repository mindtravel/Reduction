package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.openPersonalLibrary
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Starts the installed desktop backend as its own process with an isolated profile and port.
 * Everything observed here comes from that process, its files and recorded child PIDs.
 */
class DesktopExitProcessTest {
    @get:Rule val temporary = TemporaryFolder()

    private data class Started(val process: Process, val port: Int, val data: File,
                               val home: File, val config: File, val output: StringBuilder)

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun repositoryRoot(): File {
        var current = File(System.getProperty("user.dir")).absoluteFile
        while (!File(current, "settings.gradle.kts").isFile && current.parentFile != null) current = current.parentFile
        return current
    }

    private fun startBackend(root: File, data: File, config: File, tools: File, home: File,
                             port: Int, python: File? = null): Started {
        val distribution = File(System.getProperty("reduction.desktopDistribution")
            ?: throw AssertionError("reduction.desktopDistribution is not configured"))
        val lib = File(distribution, "lib")
        assertTrue("desktop distribution lib missing: $lib", lib.isDirectory)
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val command = listOf(java, "-Dfile.encoding=UTF-8", "-Duser.home=${home.absolutePath}",
            "-cp", File(lib, "*").path, "com.mindtravel.reduction.app.desktophost.DesktopEntryKt", port.toString())
        val repository = repositoryRoot()
        val builder = ProcessBuilder(command).directory(repository)
        builder.environment().apply {
            put("REDUCTION_ROOT", repository.absolutePath)
            put("REDUCTION_CONFIG_DIR", config.absolutePath)
            put("REDUCTION_DATA_DIR", data.absolutePath)
            put("REDUCTION_TOOLS_DIR", tools.absolutePath)
            put("HOME", home.absolutePath)
            put("DEEPSEEK_API_KEY", "")
            if (python != null) put("REDUCTION_PYTHON", python.absolutePath)
        }
        val process = builder.start()
        val output = StringBuilder()
        Thread({ process.inputStream.bufferedReader().use { reader -> while (true) output.append(reader.readLine() ?: break).append('\n') } }).apply { isDaemon = true; start() }
        Thread({ process.errorStream.bufferedReader().use { reader -> while (true) output.append(reader.readLine() ?: break).append('\n') } }).apply { isDaemon = true; start() }
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive) throw AssertionError("backend exited early:\n$output")
            if (runCatching {
                    val connection = URL("http://127.0.0.1:$port/pet").openConnection() as HttpURLConnection
                    connection.connectTimeout = 500; connection.readTimeout = 500
                    connection.responseCode == 200
                }.getOrDefault(false)) break
            Thread.sleep(100)
        }
        check(process.isAlive) { "backend did not start:\n$output" }
        return Started(process, port, data, home, config, output)
    }

    private fun request(port: Int, path: String, body: String? = null): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        connection.connectTimeout = 2000
        connection.readTimeout = 8000
        connection.setRequestProperty("X-Reduction", "1")
        if (body != null) {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        return code to text
    }

    private fun lockFree(data: File): Boolean {
        val lockFile = File(data, ".reduction-desktop.lock")
        return try {
            FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                val lock = channel.tryLock() ?: return false
                lock.release()
                true
            }
        } catch (_: Exception) { false }
    }

    private fun assertCleanShutdown(started: Started, childPid: Long? = null) {
        assertTrue("backend must exit within five seconds:\n${started.output}",
            started.process.waitFor(5, TimeUnit.SECONDS))
        assertEquals("clean exit code:\n${started.output}", 0, started.process.exitValue())
        if (childPid != null) assertTrue("recorded child PID $childPid must have exited",
            ProcessHandle.of(childPid).map { !it.isAlive }.orElse(true))
        assertFalse(File(started.data, "personal.sqlite3-wal").exists())
        assertTrue("data directory lock must be released", lockFree(started.data))
    }

    @Test fun noWorkExitsDirectlyAndEndsAChildStartedByTheBackend() {
        val base = temporary.newFolder("direct")
        val root = File(base, "root").apply { mkdirs() }
        val data = File(base, "data").apply { mkdirs() }
        val config = File(base, "config").apply { mkdirs() }
        val tools = File(base, "tools").apply { mkdirs() }
        val home = File(base, "home").apply { mkdirs() }
        val port = freePort()
        val pidFile = File(base, "fake-child.pid")
        val python = File(base, "fake-python.sh").apply {
            writeText("#!/bin/sh\nprintf '%s' \$\$ > \"${pidFile.absolutePath}\"\nsleep 60\n")
            setExecutable(true)
        }
        // Seed one ordinary card in the isolated library so the backend can start its Python CARD worker.
        openPersonalLibrary(data) { JdbcLedger(File(data, "personal.sqlite3")) }.use { store ->
            CardRepository(store, File(data, ".cards-render")).create("退出测试卡", "<p>正文</p>", "资料")
        }
        val started = startBackend(root, data, config, tools, home, port, python)
        var childPid: Long? = null
        try {
            // A CARD export blocks while the backend-owned Python process is alive.
            Thread {
                runCatching { request(port, "/bridge/exportCard",
                    JSONArray(listOf("退出测试卡", "markdown")).toString()) }
            }.apply { isDaemon = true; start() }
            val deadline = System.currentTimeMillis() + 10_000
            while (!pidFile.isFile && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue("backend must have started the CARD child", pidFile.isFile)
            childPid = pidFile.readText().trim().toLong()
            assertTrue("fixture child must be alive", ProcessHandle.of(childPid!!).map { it.isAlive }.orElse(false))
            val (code, answer) = request(port, "/exit", "{}")
            assertEquals(200, code)
            assertEquals("exiting", JSONObject(answer).optString("status"))
            assertCleanShutdown(started, childPid)
        } finally {
            if (started.process.isAlive) started.process.destroyForcibly()
            started.process.waitFor(5, TimeUnit.SECONDS)
            childPid?.let { pid -> ProcessHandle.of(pid).ifPresent { if (it.isAlive) it.destroyForcibly() } }
        }
    }

    @Test fun pendingWorkAsksOnceAndCancelKeepsRunning() {
        val base = temporary.newFolder("confirm")
        val root = File(base, "root").apply { mkdirs() }
        val data = File(base, "data").apply { mkdirs() }
        val config = File(base, "config").apply { mkdirs() }
        val tools = File(base, "tools").apply { mkdirs() }
        val home = File(base, "home").apply { mkdirs() }
        val port = freePort()
        val started = startBackend(root, data, config, tools, home, port)
        try {
            val (workCode, _) = request(port, "/exit/work",
                JSONObject().put("items", JSONArray(listOf("输入框有草稿", "1 项卡片保存结果待核对"))).toString())
            assertEquals(200, workCode)
            val (code, answer) = request(port, "/exit", "{}")
            assertEquals(200, code)
            val first = JSONObject(answer)
            assertEquals("confirm", first.optString("status"))
            assertEquals(2, first.optInt("count"))
            assertEquals(listOf("输入框有草稿", "1 项卡片保存结果待核对"),
                first.getJSONArray("items").let { list -> (0 until list.length()).map { list.getString(it) } })
            // Cancelling means not confirming: the process and its directory lock stay as they were.
            assertTrue(started.process.isAlive)
            assertFalse("lock must still be held while running", lockFree(started.data))
            val confirmed = request(port, "/exit", "{\"confirm\":true}")
            assertEquals(200, confirmed.first)
            assertEquals("exiting", JSONObject(confirmed.second).optString("status"))
            assertCleanShutdown(started)
        } finally {
            if (started.process.isAlive) started.process.destroyForcibly()
            started.process.waitFor(5, TimeUnit.SECONDS)
        }
    }
}
