package com.mindtravel.reduction.checks.desktopwindows.opencode

import com.mindtravel.reduction.plugin.harness.opencode.OpenCodeDirectories
import com.mindtravel.reduction.runtime.platform.PlatformProcesses



import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class OpenCodeDirectoriesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val platform = object : PlatformProcesses {
        override fun localPath(path: String) = File(path)
        override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> = error("No executor needed for directory selection")
    }

    @Test fun managedWorkspaceFollowsDocumentedLifecycleAndKeepsExternalGrantsSeparate() {
        val data = temporary.newFolder("data").canonicalFile
        val external = temporary.newFolder("external").canonicalFile
        val secret = File(data, "settings-secret").apply { writeText("KEEP_PRIVATE") }
        val settings = AppSettings()
        val before = settings.toJson().toString()
        val directories = OpenCodeDirectories(data, listOf(data), platform)
        val traces = JSONArray()
        fun step(event: String, state: String) = JSONObject().put("event", event).put("state", state)
        val main = JSONArray()

        assertFalse(File(data, "opencode/workspace").exists())
        val selected = directories.select(null, settings, write = true)
        assertTrue(selected.managed); assertTrue(selected.excluded.isEmpty())
        assertEquals(File(data, "opencode/workspace"), selected.directory)
        val resultFile = File(selected.directory, "result.txt").apply { writeText("first result") }
        assertEquals("KEEP_PRIVATE", secret.readText())
        main.put(step("OC14", "Available"))

        assertEquals(selected, directories.select("", settings, write = false))
        assertEquals("first result", resultFile.readText())
        assertEquals(before, settings.toJson().toString())
        main.put(step("OC15", "Available"))

        val reopened = OpenCodeDirectories(data, listOf(data), platform)
        for (action in listOf("starting", "done", "cancelled")) {
            val receipt = JSONObject().put("managedWorkspace", true).put("directory", selected.directory.path)
                .put("status", action).put("output", selected.directory.path)
                .put("error", secret.path).put("diagnostic", directories.root.path).put("nextOffset", 12000)
            val visible = reopened.visibleResult(receipt, settings, stopping = action == "cancelled")
            assertFalse(visible.has("directory")); assertFalse(visible.has("managedWorkspace"))
            assertEquals("internal", visible.getString("workspace"))
            assertEquals(12000, visible.getInt("nextOffset"))
            assertFalse(visible.toString().contains(data.path))
        }
        main.put(step("OC17", "Available")); traces.put(main)

        val windowsPath = "C:\\AppData\\Reduction\\opencode\\workspace"
        val mapped = OpenCodeDirectories(data, listOf(data), object : PlatformProcesses {
            override fun localPath(path: String) = if (path == windowsPath) selected.directory else File(path)
            override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> = error("No process")
        })
        val paths = windowsPath + " | C:/AppData/Reduction/opencode/workspace | /mnt/c/AppData/Reduction/opencode/workspace"
        val windowsReceipt = mapped.visibleResult(JSONObject().put("managedWorkspace", true).put("directory", windowsPath)
            .put("output", paths).put("error", paths).put("diagnostic", paths), settings, stopping = false)
        for (field in listOf("output", "error", "diagnostic"))
            assertEquals("[应用内部目录] | [应用内部目录] | [应用内部目录]", windowsReceipt.getString(field))

        assertThrows(ToolProblem::class.java) { reopened.checkStored(data.path, true, settings) }
        assertThrows(ToolProblem::class.java) { reopened.checkStored(external.path, true, settings) }
        assertThrows(ToolProblem::class.java) { reopened.checkStored(selected.directory.path, false, settings) }
        assertThrows(ToolProblem::class.java) { directories.select(external.path, settings, write = false) }
        val readOnly = settings.copy(agentDirectories = listOf(AgentDirectory(external.path, false)))
        assertEquals(external, directories.select(external.path, readOnly, false).directory)
        assertThrows(ToolProblem::class.java) { directories.select(external.path, readOnly, true) }
        val granted = settings.copy(agentDirectories = listOf(AgentDirectory(external.path, true), AgentDirectory(data.path, true)))
        assertEquals(external, directories.select(external.path, granted, true).directory)
        val externalReceipt = JSONObject().put("directory", external.path).put("output", external.path)
        assertEquals(externalReceipt.toString(), directories.visibleResult(JSONObject(externalReceipt.toString()), granted, false).toString())
        assertThrows(ToolProblem::class.java) { directories.select(data.path, granted, true) }
        assertThrows(ToolProblem::class.java) { directories.select(File(external, "../data").path, granted, true) }
        traces.put(JSONArray().put(step("OC18", "Missing")))

        resultFile.delete(); assertTrue(selected.directory.delete())
        Files.createSymbolicLink(selected.directory.toPath(), external.toPath())
        try {
            assertThrows(ToolProblem::class.java) { directories.select(null, settings, true) }
            assertThrows(ToolProblem::class.java) { reopened.checkStored(selected.directory.path, true, settings) }
            assertTrue(external.listFiles()!!.isEmpty())
        } finally { Files.delete(selected.directory.toPath()) }
        assertTrue(directories.root.delete())
        Files.createSymbolicLink(directories.root.toPath(), external.toPath())
        try {
            assertThrows(ToolProblem::class.java) { directories.select(null, settings, true) }
            assertTrue(external.listFiles()!!.isEmpty())
        } finally { Files.delete(directories.root.toPath()) }
        traces.put(JSONArray().put(step("OC16", "Missing")))

        val check = requireNotNull(System.getProperty("reduction.opencodeWorkspaceCheck"))
        val process = ProcessBuilder("node", check).redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(JSONObject().put("traces", traces).toString()) }
        assertTrue("OC14–OC18 state verifier timed out", process.waitFor(15, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.exitValue())
    }
}
