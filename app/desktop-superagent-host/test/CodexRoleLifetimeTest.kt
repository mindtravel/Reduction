package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.model.codex.CodexFixture
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionToolIntent
import com.mindtravel.reduction.plugin.model.codex.CodexModelSession
import com.mindtravel.reduction.plugin.model.codex.CodexProcesses
import com.mindtravel.reduction.plugin.model.codex.CodexRole
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.model.LocalModelCatalog
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletionStage

class CodexRoleLifetimeTest {
    @get:Rule val folder = TemporaryFolder()

    private val tools = listOf(
        ToolSpec("lookup", "查询资料", listOf(ToolParam("round", "轮次", jsonType = com.mindtravel.reduction.runtime.api.model.JsonType.Integer))),
        ToolSpec("remember", "记录结果", listOf(ToolParam("round", "轮次", jsonType = com.mindtravel.reduction.runtime.api.model.JsonType.Integer)))
    )

    private fun scenario(messages: Int, toolsPerMessage: Int) = JSONObject()
        .put("turns", JSONArray((1..messages).map {
            JSONArray((0 until toolsPerMessage).map { index -> tools[index % tools.size].name })
        }))
        .put("legacyTools", messages * toolsPerMessage)
        .put("final", "完成")

    private fun <T> get(stage: CompletionStage<T>): T = stage.toCompletableFuture().get(15, TimeUnit.SECONDS)

    @Test fun fiveUserMessagesReuseOneProcessThreadAndSendOnlyNewInput() {
        CodexFixture.create(scenario(5, 2)).use { fixture ->
            val inbox = SessionInbox(JdbcSqliteDatabase(folder.newFile("sessions.sqlite")))
            val control = Executors.newSingleThreadExecutor()
            val outputs = LinkedBlockingQueue<String>()
            val errors = LinkedBlockingQueue<Throwable>()
            val observed = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
            val catalog = LocalModelCatalog(CodexRole("fixture", fixture.executable.path, "fixture"))
            val info = SessionInfo("master", "/isolated/workspace", "跨消息会话", SessionRole.orchestrator)
            val host = object : NativeSessionsHost {
                override fun openModel(info: SessionInfo): ModelSession = catalog.open("sample")
                override fun tools(info: SessionInfo, cancellation: CancelSignal): HarnessTools = object : HarnessTools {
                    override fun declarations() = tools
                    override fun execute(call: ToolCall, executionId: String, requestId: String) =
                        HarnessToolResult("结果 ${call.name} ${call.id}", true)
                }
                override fun systemPrompt(info: SessionInfo) = "你是用于测试的助手。"
                override fun checkActive(info: SessionInfo) {}
                override fun recoverToolResult(info: SessionInfo, intent: SessionToolIntent): HarnessToolResult? = null
                override fun observe(info: SessionInfo, type: String, data: JSONObject) {
                    observed += JSONObject().put("type", type).put("data", data)
                }
            }
            val sessions = NativeSessions(inbox, host, control)
            try {
                sessions.subscribe(object : NativeSessionListener {
                    override fun output(sessionId: String, text: String) { outputs.add(text) }
                    override fun error(sessionId: String, failure: Throwable) { errors.add(failure) }
                })
                get(sessions.ensure(info))
                for (message in 1..5) {
                    get(sessions.prompt(info.id, "request-$message", "消息 $message", DeliveryMode.Steer))
                    val delivered = outputs.poll(15, TimeUnit.SECONDS)
                    if (delivered == null) {
                        get(sessions.whenIdle(info.id))
                        throw AssertionError("消息 $message produced no output; error=${errors.poll()} observed=$observed")
                    }
                    assertEquals("消息 $message", "完成", delivered)
                    get(sessions.whenIdle(info.id))
                    assertTrue("unexpected session error: ${errors.peek()}", errors.isEmpty())
                }
                val rows = fixture.trace()
                val starts = rows.filter { it.optString("event") == "start" }
                val threads = rows.filter { it.optString("event") == "thread" }
                val turns = rows.filter { it.optString("event") == "turn" }
                val recvs = rows.filter { it.optString("event") == "recv" }
                val injects = recvs.filter { it.optString("method") == "thread/inject_items" }
                val sends = JSONArray()
                var pendingInject = 0
                for (row in recvs) {
                    when (row.optString("method")) {
                        "thread/inject_items" -> pendingInject += row.optInt("bytes")
                        "turn/start" -> {
                            val input = row.getJSONArray("input")
                            val text = input.getJSONObject(0).getString("text")
                            sends.put(JSONObject().put("message", sends.length() + 1).put("text", text)
                                .put("turnBytes", row.optInt("bytes")).put("injectBytes", pendingInject)
                                .put("bytes", row.optInt("bytes") + pendingInject))
                            pendingInject = 0
                        }
                    }
                }
                val messageBytes = (0 until sends.length()).map { sends.getJSONObject(it).getInt("bytes") }
                val measurements = JSONObject()
                    .put("environment", "native-sessions")
                    .put("messages", 5)
                    .put("toolsPerMessage", 2)
                    .put("processStarts", starts.size)
                    .put("threads", threads.size)
                    .put("turnStarts", turns.size)
                    .put("injectItems", injects.size)
                    .put("toolCalls", rows.count { it.optString("event") == "toolCall" })
                    .put("messageSends", sends)
                    .put("messageBytesMin", messageBytes.minOrNull() ?: 0)
                    .put("messageBytesMax", messageBytes.maxOrNull() ?: 0)
                val evidence = File("build/codex-role-lifetime.json")
                evidence.parentFile?.mkdirs()
                evidence.writeText(measurements.toString())
                println("CODEX_ROLE_LIFETIME " + measurements.toString())
                assertEquals("one resident process", 1, starts.size)
                assertEquals("one resident process holder", 1, CodexProcesses.list().size)
                val pid = CodexProcesses.list().single().pid
                assertEquals("one resident thread", 1, threads.size)
                assertEquals("one Codex turn per user message", 5, turns.size)
                assertEquals("ten tool calls", 10, measurements.getInt("toolCalls"))
                assertTrue("history injected at most once", injects.size <= 1)
                assertEquals("each user message sent only its new text", (1..5).map { "消息 $it" },
                    (0 until sends.length()).map { sends.getJSONObject(it).getString("text") })
                assertTrue("message bytes do not grow with history", messageBytes.maxOrNull()!! - messageBytes.minOrNull()!! <= 32)
                sessions.close()
                assertFalse("role close must confirm process exit", ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
                assertTrue("role close must release process holder", CodexProcesses.list().isEmpty())
            } finally {
                runCatching { sessions.close() }
                control.shutdownNow()
                inbox.close()
            }
        }
    }
}
