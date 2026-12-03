package com.mindtravel.reduction.app.desktophost.host.tools

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.app.desktophost.host.activity.AgentActivity
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Start a fresh read-only session in the host CLI's existing account. */
class CodexSessionTool(
    private val data: File,
    private val journal: PersonalLog? = null,
    private val astraOnly: Boolean = false
) : ChatTool {
    override val spec = ToolSpec(
        name = "start_codex_session",
        description = "用户明确要求新开本机 Codex 会话时使用。传入第一条消息。创建后自动指定为 Reduction 当前的本机会话，返回编号。",
        parameters = listOf(ToolParam("prompt", "新会话的第一条消息", required = true))
    )

    private val pending = File(data, "codex-binding-pending.json")
    private companion object { val lock = Any() }

    private fun bind(id: String): String {
        val record = JSONObject().put("session_id", id).put("binding", "assigned")
        val temp = File.createTempFile("codex-binding-", ".tmp", data)
        try {
            temp.writeText(record.toString())
            java.nio.file.Files.move(temp.toPath(), File(data, "codex-binding.json").toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        return record.toString()
    }

    override fun execute(argumentsJson: String): String = synchronized(lock) { start(argumentsJson) }

    private fun start(argumentsJson: String): String {
        val prompt = JSONObject(argumentsJson).getString("prompt")
        require(prompt.isNotBlank() && prompt.length <= 8000)
        check(!pending.exists()) { "存在未处理的旧会话绑定，请先显式处理；原件未修改" }
        val process = ProcessBuilder(buildList {
            val executable = DesktopRuntime.platform.execution.codexExecutable()
            addAll(listOf(executable, "exec", "--json", "--skip-git-repo-check", "--sandbox", "read-only"))
            if (astraOnly) addAll(listOf("-c", "model_provider=\"dots\"", "-m", "gpt-6.2-astra-dot"))
            add("-")
        }).directory(data).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val activity = AgentActivity.begin(if (prompt.startsWith("验收")) "验收" else "只读分析", prompt, false)
        val started = CompletableFuture<String>()
        thread(isDaemon = true) {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (started.isDone) continue
                        val event = runCatching { JSONObject(line) }.getOrNull() ?: continue
                        if (event.optString("type") == "thread.started") {
                            event.optString("thread_id").takeIf { it.isNotBlank() }?.let { started.complete(it) }
                        }
                    }
                }
            } finally {
                AgentActivity.end(activity)
                started.completeExceptionally(IllegalStateException("Windows Codex 未返回会话编号"))
            }
        }
        thread(isDaemon = true) {
            if (!process.waitFor(90, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        val id = try {
            process.outputStream.bufferedWriter().use { it.write(prompt) }
            started.get(90, TimeUnit.SECONDS)
        } catch (failure: Exception) {
            process.destroyForcibly()
            throw failure
        }
        journal?.codex("session", id)
        return bind(id)
    }
}
