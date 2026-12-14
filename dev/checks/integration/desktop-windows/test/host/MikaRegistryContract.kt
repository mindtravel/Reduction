package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.plugin.DevicePlugin
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Run the chat registry with a recording CLI and without access to a phone. */
internal object MikaRegistryContract {
    fun verify(config: File) {
        val fixture = File(config, "mika-cli-fixture").apply { mkdirs() }
        val cli = File(fixture, if (DesktopRuntime.platform.execution.nativeWorkspacePaths) "mika.cmd" else "mika")
        cli.writeText(if (DesktopRuntime.platform.execution.nativeWorkspacePaths) listOf(
            "@echo off", ">\"%MIKA_TEST_DIR%\\args\" echo %*", "set \"body=\"", "set /p body=",
            "set \"tid=%4\"", "if \"%3\"==\"run\" set \"tid=%5\"",
            ">\"%MIKA_TEST_DIR%\\input\" echo(%body%)",
            "echo {\"status\":\"fixture_ok\",\"accepted\":true,\"task_id\":\"%tid%\"}"
        ).joinToString("\r\n", postfix = "\r\n") else
            "#!/bin/sh\nprintf '%s\\n' \"\$*\" > \"\$MIKA_TEST_DIR/args\"\n" +
                "tid=\"\$4\"; [ \"\$3\" = \"run\" ] && tid=\"\$5\"\n" +
                "cat > \"\$MIKA_TEST_DIR/input\"\nprintf '{\"status\":\"fixture_ok\",\"accepted\":true,\"task_id\":\"%s\"}\\n' \"\$tid\"\n")
        if (!DesktopRuntime.platform.execution.nativeWorkspacePaths) check(cli.setExecutable(true))
        val java = File(System.getProperty("java.home"), if (DesktopRuntime.platform.execution.nativeWorkspacePaths) "bin/java.exe" else "bin/java")
        val provider = PluginHost.shared().all(DevicePlugin::class.java).single { it.id == "mika-phone" }
        val jar = File(provider.javaClass.protectionDomain.codeSource.location.toURI()).canonicalFile
        check(jar.isFile && jar.name == "mika.jar") { "Mika must come from its own distribution JAR: $jar" }
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator)
        val withoutMika = classpath.filterNot { File(it).canonicalFile == jar }
        check(withoutMika.size < classpath.size)
        for (present in listOf(false, true)) {
            val paths = if (present) classpath else withoutMika
            val process = ProcessBuilder(java.path, "-cp", paths.joinToString(File.pathSeparator),
                MikaRegistryContract::class.java.name, config.absolutePath, present.toString()).inheritIO().apply {
                environment()["REDUCTION_MIKA_CLI"] = cli.absolutePath
                environment()["MIKA_TEST_DIR"] = fixture.absolutePath
                environment().remove("REDUCTION_MIKA_URL")
                environment().remove("REDUCTION_MIKA_TOKEN_FILE")
            }.start()
            try {
                check(process.waitFor(25, TimeUnit.SECONDS) && process.exitValue() == 0) { "Mika registry fixture failed (present=$present)" }
            } finally {
                if (process.isAlive) process.destroyForcibly().waitFor()
            }
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        val plugins = ToolPlugins(File(args[0]))
        val registry = ToolRegistry(plugins.nativeTools())
        val workspace = WorkspaceTools({ WorkspaceGrant() }, {})
        plugins.registerNativeTools(workspace)
        val names = setOf("mika_phone_task", "mika_phone_status", "mika_phone_reply", "mika_phone_cancel")
        val tailscale = setOf("tailscale_status", "tailscale_config_read", "tailscale_config_write")
        if (!args[1].toBooleanStrict()) {
            check(PluginHost.shared().all(DevicePlugin::class.java).none { it.id == "mika-phone" })
            check(registry.specs().none { it.name in names } && workspace.tools.none { it.spec.name in names })
            check(names.none(plugins::permits))
            check(registry.executeWithOutcome("mika_phone_status", "{}").errorCode == "unknown_tool")
            check(runCatching { workspace.invoke("mika_phone_status", JSONObject()) }.isFailure)
            println("PASS omitted mika.jar; previously enabled Mika is unavailable to both chat and workspace registries")
            return
        }
        check(workspace.tools.map { it.spec.name }.containsAll(names))
        for (name in names) {
            check(workspace.origins().getString(name) == "mika-phone")
            check(workspace.effect(name, JSONObject()).needsReconciliation == (name != "mika_phone_status"))
        }
        val declarations = registry.specs()
        check(declarations.map { it.name }.toSet() == names + tailscale)
        val mikaDeclarations = declarations.filter { it.name in names }
        check(mikaDeclarations.size == 4 && mikaDeclarations.all { spec -> spec.parameters.single { it.name == "summary" }.required })
        val fixture = File(System.getenv("MIKA_TEST_DIR"))
        val id = UUID.randomUUID().toString()
        val summary = "核对手机测试状态"
        fun call(name: String, fields: JSONObject, command: String, input: String = "", taskId: String? = null) {
            val arguments = fields.put("summary", summary).toString()
            check(registry.summary(name, arguments) == summary)
            val result = registry.executeWithOutcome(name, arguments)
            check(result.status == ToolExecution.Status.SUCCEEDED) { "$name failed: " + result.text }
            val output = JSONObject(result.text)
            check(output.getString("status") == "fixture_ok")
            if (taskId != null) check(output.getString("task_id") == taskId)
            check(File(fixture, "args").readText().trimEnd() == "--json $command")
            check(File(fixture, "input").readText().trimEnd() == input)
        }
        call("mika_phone_status", JSONObject(), "doctor")
        call("mika_phone_task", JSONObject().put("goal", "Open the clock").put("request_id", id),
            "task run --request-id $id --goal-file -", "Open the clock", id)
        val named = "dd7d9605-185d-321c-8324-74b5e831f593"
        repeat(2) {
            call("mika_phone_task", JSONObject().put("goal", "Open the clock").put("request_id", "test_clock_20261126"),
                "task run --request-id $named --goal-file -", "Open the clock", named)
        }
        val second = "b93f0d5e-490e-3f6d-9d89-6928e10efb66"
        call("mika_phone_task", JSONObject().put("goal", "Open the clock").put("request_id", "test_clock_other"),
            "task run --request-id $second --goal-file -", "Open the clock", second)
        call("mika_phone_reply", JSONObject().put("task_id", id).put("action", "answer").put("text", "Continue"),
            "task answer $id --text-file -", "Continue", id)
        call("mika_phone_cancel", JSONObject().put("task_id", id), "task cancel $id", taskId = id)
        val invalid = registry.executeWithOutcome("mika_phone_status", JSONObject().put("summary", summary).put("other", true).toString())
        check(invalid.errorCode == "invalid_arguments")
        println("PASS chat registry retained Mika summaries, stable retry keys and distinct task IDs, and delivered exact commands and stdin to the CLI")
    }
}
