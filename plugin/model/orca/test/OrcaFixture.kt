package com.mindtravel.reduction.plugin.model.orca

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticCapture
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** A fake orca.exe in a temporary folder, plus a ticket folder for it to work in. */
internal class OrcaFixture private constructor(val folder: File, val workspace: File) : AutoCloseable {
    val environment get() = mapOf(OrcaInstall.OVERRIDE to File(folder, "orca.exe").path)
    private val lists = OrcaModelLists()
    /** Every plugin of one fixture shares one model-list cache, as the bindings of one plugin do. */
    fun plugin() = OrcaPlugin(environment, OrcaTiming(pollMillis = 10, idleMillis = 5_000, commandMillis = 20_000), lists)
    fun calls(): List<List<String>> = File(folder, "trace.jsonl").takeIf { it.isFile }?.readLines().orEmpty()
        .filter(String::isNotBlank).map { line -> JSONObject(line).getJSONArray("args").let { a -> (0 until a.length()).map(a::getString) } }
    fun calls(command: String) = calls().filter { it.joinToString(" ").startsWith(command) }
    fun state() = JSONObject(File(folder, "state.json").readText())
    override fun close() { folder.deleteRecursively(); workspace.deleteRecursively() }

    companion object {
        fun signedIn() = JSONObject()
            .put("codex", JSONObject().put("accounts", JSONArray()).put("activeAccountId", JSONObject.NULL)
                .put("systemDefault", JSONObject().put("hasAuth", true).put("authKind", "oauth").put("email", "someone@example.invalid")))
            .put("claude", JSONObject().put("accounts", JSONArray()).put("activeAccountId", JSONObject.NULL).put("systemDefaultNeedsSignIn", "missing"))
            .put("rateLimits", JSONObject())

        fun agents() = JSONArray().put(JSONObject().put("id", "codex").put("name", "Codex").put("default", true))
            .put(JSONObject().put("id", "claude").put("name", "Claude Code").put("default", false))
            .put(JSONObject().put("id", "dsh").put("name", "DeepSeek Harness").put("default", false))

        /** What Orca lists for DeepSeek Harness: ids are Orca's own, and only some models are the default. */
        const val FLASH = "[\"deepseek-account\",\"deepseek-flash\"]"
        const val PRO = "[\"deepseek-account\",\"deepseek-v4-pro\"]"
        fun models() = JSONObject().put("dsh", JSONArray()
            .put(model(FLASH, "DeepSeek-V4.1-Flash (DeepSeek Account)", true))
            .put(model(PRO, "DeepSeek-V4-Pro (DeepSeek Account)", false)))

        private fun model(id: String, label: String, isDefault: Boolean) = JSONObject().put("id", id).put("label", label)
            .put("isDefault", isDefault).put("efforts", JSONArray().apply {
                for (effort in listOf("off", "low", "high", "max")) put(JSONObject().put("value", effort).put("label", effort))
            })

        fun tool(name: String, state: String) = JSONObject().put("kind", "tool").put("name", name).put("state", state)
        fun said(text: String) = JSONObject().put("kind", "message").put("role", "assistant").put("text", text)

        /** One finished turn: a note, a shell step that runs then completes, and a final answer. */
        fun turn(answer: String) = JSONArray()
            .put(JSONObject().put("add", said("先看看测试。")))
            .put(JSONObject().put("add", tool("shell", "running")))
            .put(JSONObject().put("finish", "completed"))
            .put(JSONObject().put("add", said(answer)))
            .put(JSONObject().put("state", "done"))

        fun create(scenario: JSONObject = JSONObject(), git: Boolean = true): OrcaFixture {
            val folder = Files.createTempDirectory("orca-fixture-").toFile().canonicalFile
            val workspace = Files.createTempDirectory("orca-ticket-").toFile().canonicalFile
            if (git) File(workspace, ".git").mkdirs()
            val source = File("test/fixtures/orca_cli.py")
            check(source.isFile) { "fixture missing at ${source.absolutePath}" }
            File(folder, "orca_cli.py").writeText(source.readText())
            val exe = File(folder, "orca.exe")
            exe.writeText("#!/bin/sh\nexec python3 \"\$(dirname \"\$0\")/orca_cli.py\" \"\$@\"\n")
            Files.setPosixFilePermissions(exe.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            val data = JSONObject(scenario.toString())
            if (!data.has("agents")) data.put("agents", agents())
            if (!data.has("accounts")) data.put("accounts", signedIn())
            if (!data.has("models")) data.put("models", models())
            if (!data.has("turns")) data.put("turns", JSONArray().put(turn("已修好 wordcount.py。")))
            File(folder, "scenario.json").writeText(data.toString())
            return OrcaFixture(folder, workspace)
        }
    }
}

internal class RecordingSpan : DiagnosticSpan {
    val events = java.util.concurrent.CopyOnWriteArrayList<Pair<String, JSONObject>>()
    override val traceId = "trace"
    override val spanId = "span"
    override val parentSpanId: String? = null
    override val component = "test"
    override val businessRefs = JSONObject()
    override val links = JSONArray()
    override fun child(component: String, refs: JSONObject) = this
    override fun withLinks(links: JSONArray) = this
    override fun relatedTrace(traceId: String, component: String, refs: JSONObject, relation: String) = this
    override fun registerSecrets(vararg values: String) = Unit
    override fun event(type: String, data: JSONObject, outcome: String, eventId: String?, occurredAtUtc: String?): JSONObject {
        events.add(type to JSONObject(data.toString())); return JSONObject().put("eventType", type)
    }
    override fun prepare(type: String, data: JSONObject, outcome: String, eventId: String, occurredAtUtc: String?) =
        JSONObject().put("eventType", type)
    override fun text(value: String, mimeType: String, name: String) = JSONObject()
    override fun json(value: Any, name: String) = JSONObject()
    override fun blob(bytes: ByteArray, mimeType: String, name: String) = JSONObject()
    override fun openTextCapture(name: String, mimeType: String) = object : DiagnosticCapture {
        override fun append(chunk: String) = Unit
        override fun interrupted(reason: String) = Unit
        override fun finish() = JSONObject()
    }
    override fun failure(type: String, error: Throwable, data: JSONObject, outcome: String): JSONObject? = null
}
