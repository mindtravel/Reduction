package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime

import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.app.desktophost.integrations.ZhihuStaffMcp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** An MCP entry registered by a historical worker still observes its assigned policy. */
internal fun verifyHistoricalStaffMcpAuthorization(temp: File) {
    val java = File(System.getProperty("java.home"), if (DesktopRuntime.platform.execution.nativeWorkspacePaths) "bin/java.exe" else "bin/java")
    val classpath = System.getProperty("java.class.path")
    try {
        for (enabled in listOf(true, false)) {
            val home = File(temp, "worker-mcp-$enabled").apply { mkdirs() }
            val config = File(home, ".config/reduction")
            WorkflowPolicy.useConfig(config)
            val policyFile = File(config, "workflow/tools.json")
            val policy = JSONObject(policyFile.readText())
                .put("windowsCodexStaff", JSONArray(if (enabled) listOf("zhihu_cli") else emptyList<String>()))
            policyFile.writeText(policy.toString())

            val diagnostic = File(home, "mcp-output")
            val command = ProcessBuilder(java.absolutePath, "-Duser.home=" + home.absolutePath, "-cp",
                classpath, ZhihuStaffMcp::class.java.name, config.absolutePath)
                .redirectErrorStream(true).redirectOutput(diagnostic)
            command.environment().remove("REDUCTION_CONFIG_DIR")
            command.environment().remove("ZHIHU_ACCESS_SECRET")
            val process = command.start()
            try {
                process.outputStream.bufferedWriter().use { input ->
                    input.appendLine("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                    if (!enabled) input.appendLine("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"zhihu_cli","arguments":{"action":"status"}}}""")
                }
                check(process.waitFor(25, TimeUnit.SECONDS)) { "Historical Staff MCP fixture timed out" }
                check(process.exitValue() == 0) { diagnostic.readText().takeLast(1600) }
                val responses = diagnostic.useLines { lines -> lines.filter { it.startsWith("{") }.map(::JSONObject).toList() }
                val declared = responses.first().getJSONObject("result").getJSONArray("tools")
                if (enabled) {
                    check(declared.length() == 1 && declared.getJSONObject(0).getString("name") == "zhihu_cli")
                } else {
                    check(declared.length() == 0 && responses.last().has("error"))
                }
            } finally {
                if (process.isAlive) process.destroyForcibly().waitFor()
            }
        }
        println("PASS historical Staff MCP declarations and disabled calls follow the assigned profile")
    } finally {
        WorkflowPolicy.useConfig(File(temp, "default-worker-role-policy"))
    }
}
