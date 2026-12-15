package com.mindtravel.reduction.plugin.model.support.codex

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.lifecycle.model.SelectingModelSession
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

class CodexSessionLifecycleTest {
    companion object {
        private val traces = JSONArray()
        @Synchronized fun record(vararg steps: Pair<String, String>) {
            traces.put(JSONArray(steps.map { (event, state) -> JSONObject().put("event", event).put("state", state) }))
        }
        @AfterClass @JvmStatic fun writeReceipts() {
            if (traces.length() > 0) File("build/codex-session.json").writeText(traces.toString())
        }
    }

    private val tools = listOf(ToolSpec("read", "读取", listOf(ToolParam("path", "路径"))))
    private val capabilities = ModelCapabilities.received(listOf("text", "image"), "discovered")
    private val system = ChatMessage(Role.SYSTEM, "角色提示")
    private val user = ChatMessage(Role.USER, "执行")

    private fun request(messages: List<ChatMessage>, requirement: ToolRequirement = ToolRequirement.AUTO) =
        ModelInput(messages, tools, requirement = requirement)

    private fun stream(session: ModelSession, input: ModelInput, signal: CancelSignal = input.cancellation): List<ChatStreamEvent> {
        val events = mutableListOf<ChatStreamEvent>()
        session.stream(input.copy(cancellation = signal)) { events += it }
        return events
    }

    private fun callOf(events: List<ChatStreamEvent>): ToolCall {
        val delta = events.first { it is ChatStreamEvent.ToolCallDelta } as ChatStreamEvent.ToolCallDelta
        return ToolCall(delta.id!!, delta.name!!, delta.arguments.orEmpty())
    }

    private fun withTool(messages: List<ChatMessage>, call: ToolCall, result: String = "回执"): List<ChatMessage> =
        messages + ChatMessage(Role.ASSISTANT, null, listOf(call)) + ChatMessage(Role.TOOL, result, toolCallId = call.id)

    private fun await(what: String, timeoutMillis: Long = 5_000, check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!check()) {
            if (System.nanoTime() >= deadline) fail("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    private fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    @Test fun laterTurnsReuseThreadAndSendOnlyNewMessages() {
        CodexFixture.create(JSONObject().put("turns", JSONArray().put(JSONArray()).put(JSONArray()))).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            var pid = 0L
            try {
                val firstMessages = listOf(system, ChatMessage(Role.USER, "第一句"))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(firstMessages)).first())
                val secondMessages = firstMessages + listOf(ChatMessage(Role.ASSISTANT, "完成"), ChatMessage(Role.USER, "第二句"))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(secondMessages)).first())
                assertEquals(1, fixture.events("start").size)
                assertEquals(1, fixture.events("thread").size)
                assertEquals(2, fixture.events("turn").size)
                assertTrue(fixture.events("inject").isEmpty())
                val turnStarts = fixture.trace().filter { it.optString("method") == "turn/start" }
                assertEquals(2, turnStarts.size)
                val secondInput = turnStarts[1].getJSONArray("input")
                assertEquals(1, secondInput.length())
                assertEquals("第二句", secondInput.getJSONObject(0).getString("text"))
                assertFalse(secondInput.toString().contains("第一句"))
                val args = fixture.events("start").single().getJSONArray("args").let { array ->
                    (0 until array.length()).map { array.getString(it) }
                }
                assertTrue(args.contains("app-server"))
                val holder = CodexProcesses.list().single()
                pid = holder.pid
                assertEquals("codex-subscription", holder.provider)
                assertEquals("sample", holder.model)
                assertTrue(holder.startedAtMillis > 0)
                assertTrue(holder.threadId.orEmpty().isNotBlank())
            } finally {
                session.close()
            }
            assertFalse("role close must confirm process exit", alive(pid))
            assertTrue("role close must release the process holder", CodexProcesses.list().isEmpty())
            record("CP01" to "Preparing", "CP02" to "Ready", "CP12" to "Ready", "CP08" to "Closing", "CP10" to "Stopped")
        }
    }

    @Test fun disconnectStopsTurnAndReapsProcess() {
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray().put("read").put("read")))
            .put("disconnect_after_calls", 1)).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample", progressTimeoutMillis = 1_000)
            try {
                val base = listOf(system, user)
                val call = callOf(stream(session, request(base)))
                val pid = CodexProcesses.list().single().pid
                val failure = runCatching {
                    stream(session, request(withTool(base, call)))
                }.exceptionOrNull()
                assertTrue("disconnect must fail the turn: $failure", failure is ModelFailure)
                assertEquals(ModelFailureKind.PROVIDER_FAILURE, (failure as ModelFailure).kind)
                assertFalse("disconnected process must exit", alive(pid))
                assertTrue(CodexProcesses.list().none { it.pid == pid })
            } finally {
                session.close()
            }
            assertEquals(1, fixture.events("start").size)
            record("CP01" to "Preparing", "CP02" to "Ready", "CP05" to "WaitingTool", "CP09" to "Closing", "CP10" to "Stopped")
        }
    }

    @Test fun cancelDuringWaitKillsProcessWithExitEvidence() {
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray().put("read")))
            .put("sleep_after_response_ms", 30_000)).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample", progressTimeoutMillis = 5_000)
            try {
                val base = listOf(system, user)
                val call = callOf(stream(session, request(base)))
                val pid = CodexProcesses.list().single().pid
                val signal = CancelSignal()
                var failure: Throwable? = null
                val worker = Thread {
                    failure = runCatching {
                        stream(session, request(withTool(base, call)), signal)
                    }.exceptionOrNull()
                }
                worker.start()
                await("fixture received the tool result") {
                    fixture.trace().any { it.optString("event") == "recv" && it.optString("kind") == "response" }
                }
                signal.cancel()
                worker.join(5_000)
                assertFalse("stream should exit after cancellation", worker.isAlive)
                assertTrue("cancellation must interrupt the stream: $failure", failure is CancellationException)
                assertFalse("cancelled process must exit", alive(pid))
                assertTrue(CodexProcesses.list().isEmpty())
            } finally {
                session.close()
            }
            assertEquals(1, fixture.events("start").size)
            record("CP01" to "Preparing", "CP02" to "Ready", "CP05" to "WaitingTool", "CP09" to "Closing", "CP10" to "Stopped")
        }
    }

    @Test fun loginInvalidationFailsWithoutApiFallback() {
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray().put("read")))
            .put("account_switch_after_calls", 1)).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample", progressTimeoutMillis = 1_000)
            try {
                val base = listOf(system, user)
                val call = callOf(stream(session, request(base)))
                val pid = CodexProcesses.list().single().pid
                val failure = runCatching {
                    stream(session, request(withTool(base, call)))
                }.exceptionOrNull()
                assertTrue(failure is ModelFailure)
                assertEquals(ModelFailureKind.PROVIDER_FAILURE, (failure as ModelFailure).kind)
                assertTrue(failure.message.orEmpty().contains("登录"))
                assertFalse(alive(pid))
                assertTrue(CodexProcesses.list().isEmpty())
            } finally {
                session.close()
            }
            assertEquals(1, fixture.events("start").size)
            assertEquals(1, fixture.events("thread").size)
            record("CP01" to "Preparing", "CP02" to "Ready", "CP05" to "WaitingTool", "CP09" to "Closing", "CP10" to "Stopped")
        }
    }

    @Test fun noProgressTimeoutFailsWithoutTotalTurnDeadline() {
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("stall_before_turn_response_ms", 2_000)).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample", progressTimeoutMillis = 150)
            try {
                val failure = runCatching {
                    stream(session, request(listOf(system, user)))
                }.exceptionOrNull()
                assertTrue(failure is ModelFailure)
                assertEquals(ModelFailureKind.PROVIDER_FAILURE, (failure as ModelFailure).kind)
                assertTrue(failure.message.orEmpty().contains("没有响应"))
                assertTrue(CodexProcesses.list().isEmpty())
            } finally {
                session.close()
            }
        }
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray().put("read").put("read").put("read")))
            .put("delay_between_calls_ms", 250)).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample", progressTimeoutMillis = 400)
            try {
                var messages = listOf(system, user)
                val started = System.nanoTime()
                repeat(3) {
                    val call = callOf(stream(session, request(messages)))
                    messages = withTool(messages, call)
                }
                val events = stream(session, request(messages))
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                assertTrue("several progress events must exceed the silence threshold, not a total turn limit: $elapsed",
                    elapsed > 400)
                assertEquals(ChatStreamEvent.Content("完成"), events.first())
            } finally {
                session.close()
            }
            assertEquals(1, fixture.events("start").size)
            assertEquals(1, fixture.events("turn").size)
            record("CP01" to "Preparing", "CP02" to "Ready", "CP05" to "WaitingTool",
                "CP06" to "WaitingTool", "CP07" to "Ready", "CP08" to "Closing", "CP10" to "Stopped")
        }
    }

    @Test fun historyRewriteRebuildsOnceReinjectsAndReportsDiagnostic() {
        val span = RecordingSpan()
        CodexFixture.create(JSONObject().put("turns", JSONArray().put(JSONArray()).put(JSONArray()))).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            try {
                val first = listOf(system, ChatMessage(Role.USER, "第一句"))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(first).copy(diagnostic = span)).first())
                val rewritten = listOf(system, ChatMessage(Role.USER, "第一句被改写"), ChatMessage(Role.ASSISTANT, "完成"),
                    ChatMessage(Role.USER, "第二句"))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(rewritten).copy(diagnostic = span)).first())
                assertEquals(2, fixture.events("start").size)
                assertEquals(2, fixture.events("thread").size)
                val injected = fixture.trace().single { it.optString("method") == "thread/inject_items" }
                assertTrue(injected.getJSONArray("items").toString().contains("第一句被改写"))
                val rebuilt = span.events.single { it.first == "model.session_rebuilt" }.second
                assertEquals("history_changed", rebuilt.getString("reason"))
                assertEquals(1, CodexProcesses.list().size)
            } finally {
                session.close()
            }
            assertTrue(CodexProcesses.list().isEmpty())
            record("CP01" to "Preparing", "CP02" to "Ready", "CP13" to "Rebuilding", "CP14" to "Ready",
                "CP08" to "Closing", "CP10" to "Stopped")
        }
    }

    @Test fun rebuildRefusalStopsBeforeSendingTheTurn() {
        val span = RecordingSpan()
        CodexFixture.create(JSONObject().put("turns", JSONArray().put(JSONArray()))).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            try {
                val first = listOf(system, ChatMessage(Role.USER, "第一句"))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(first).copy(diagnostic = span)).first())
                val config = JSONObject(File(fixture.folder, "fixture_config.json").readText())
                config.put("instruction_sources", JSONArray().put("C:/project/AGENTS.md"))
                File(fixture.folder, "fixture_config.json").writeText(config.toString())
                val rewritten = listOf(system, ChatMessage(Role.USER, "第一句被改写"), ChatMessage(Role.ASSISTANT, "完成"),
                    ChatMessage(Role.USER, "第二句"))
                val failure = runCatching { stream(session, request(rewritten).copy(diagnostic = span)) }.exceptionOrNull()
                assertTrue(failure is ModelFailure)
                assertEquals(1, fixture.events("turn").size)
                assertEquals(2, fixture.events("start").size)
                assertEquals("history_changed", span.events.single { it.first == "model.session_rebuilt" }.second.getString("reason"))
                assertTrue(CodexProcesses.list().isEmpty())
            } finally {
                session.close()
            }
            record("CP01" to "Preparing", "CP02" to "Ready", "CP13" to "Rebuilding", "CP15" to "Closing",
                "CP10" to "Stopped")
        }
    }

    @Test fun processExitIsRebuiltOnceWithHistoryOnTheNextMessage() {
        val span = RecordingSpan()
        CodexFixture.create(JSONObject().put("turns", JSONArray().put(JSONArray()).put(JSONArray()))).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            var oldPid = 0L
            try {
                val first = listOf(system, ChatMessage(Role.USER, "第一句"))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(first).copy(diagnostic = span)).first())
                oldPid = CodexProcesses.list().single().pid
                ProcessHandle.of(oldPid).orElseThrow().destroyForcibly()
                await("process exit") { !alive(oldPid) }
                val next = first + listOf(ChatMessage(Role.ASSISTANT, "完成"), ChatMessage(Role.USER, "第二句"))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(next).copy(diagnostic = span)).first())
                assertEquals(2, fixture.events("start").size)
                assertEquals(2, fixture.events("thread").size)
                assertEquals(1, fixture.events("inject").size)
                assertEquals("connection_closed", span.events.single { it.first == "model.session_rebuilt" }.second.getString("reason"))
                val holder = CodexProcesses.list().single()
                assertNotEquals(oldPid, holder.pid)
                assertTrue(alive(holder.pid))
            } finally {
                session.close()
            }
            assertTrue(CodexProcesses.list().isEmpty())
            record("CP01" to "Preparing", "CP02" to "Ready", "CP13" to "Rebuilding", "CP14" to "Ready",
                "CP08" to "Closing", "CP10" to "Stopped")
        }
    }

    @Test fun logoutBetweenMessagesRejectsTheNextMessageAndReapsTheProcess() {
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray()).put(JSONArray()))
            .put("api_after_turns", 1)).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            var pid = 0L
            try {
                val first = listOf(system, ChatMessage(Role.USER, "第一句"))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(first)).first())
                pid = CodexProcesses.list().single().pid
                val next = first + listOf(ChatMessage(Role.ASSISTANT, "完成"), ChatMessage(Role.USER, "第二句"))
                val failure = runCatching { stream(session, request(next)) }.exceptionOrNull()
                assertTrue(failure is ModelFailure)
                assertEquals(ModelFailureKind.PROVIDER_FAILURE, (failure as ModelFailure).kind)
                assertTrue(failure.message.orEmpty().contains("登录"))
                assertEquals(1, fixture.events("turn").size)
                assertFalse(alive(pid))
                assertTrue(CodexProcesses.list().isEmpty())
            } finally {
                session.close()
            }
            record("CP01" to "Preparing", "CP02" to "Ready", "CP08" to "Closing", "CP10" to "Stopped")
        }
    }

    @Test fun versionCheckPrefersHandshakeThenCommandLineAndRefusesOldVersions() {
        fun run(handshake: String, cli: String): Result<List<ChatStreamEvent>> =
            CodexFixture.create(JSONObject()
                .put("turns", JSONArray().put(JSONArray()))
                .put("user_agent", handshake)
                .put("cli_version", cli)).use { fixture ->
                val result = runCatching {
                    CodexModelSession(fixture.executable, capabilities, "sample").use { session ->
                        stream(session, request(listOf(system, ChatMessage(Role.USER, "一句"))))
                    }
                }
                result.fold({
                    assertTrue("old version must fail: $handshake/$cli", handshake != "codex-cli 0.171.0" && cli != "codex-cli 0.171.0")
                    assertEquals(1, fixture.events("thread").size)
                }, { failure ->
                    assertTrue(failure is ModelFailure)
                    assertEquals(ModelFailureKind.UNSUPPORTED, (failure as ModelFailure).kind)
                    assertTrue(failure.message.orEmpty().contains("Codex 版本太旧，需要升级到 0.177.4"))
                    assertTrue(fixture.events("thread").isEmpty())
                    assertTrue(fixture.events("turn").isEmpty())
                    assertTrue(CodexProcesses.list().isEmpty())
                })
                result
            }
        val oldHandshake = CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("user_agent", "codex-cli 0.171.0")
            .put("cli_version", "codex-cli 0.178.0")).use { fixture ->
            val failure = runCatching {
                CodexModelSession(fixture.executable, capabilities, "sample").use { session ->
                    stream(session, request(listOf(system, ChatMessage(Role.USER, "一句"))))
                }
            }.exceptionOrNull()
            assertTrue(failure is ModelFailure)
            assertTrue(failure!!.message.orEmpty().contains("Codex 版本太旧，需要升级到 0.177.4"))
            assertTrue("handshake version takes priority over --version", fixture.events("version").isEmpty())
            assertTrue(fixture.events("thread").isEmpty())
            failure
        }
        assertTrue(oldHandshake is ModelFailure)
        assertTrue(run("fixture", "codex-cli 0.171.0").isFailure)
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("user_agent", "fixture")).use { fixture ->
            CodexModelSession(fixture.executable, capabilities, "sample").use { session ->
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(listOf(system, ChatMessage(Role.USER, "一句")))).first())
            }
            assertEquals("unparseable handshake falls back to --version", 1, fixture.events("version").size)
            assertEquals(1, fixture.events("thread").size)
        }
        record("CP01" to "Preparing", "CP03" to "Closing", "CP10" to "Stopped")
    }

    @Test fun repeatedImageIsNotResentWithHistoryOnLaterUserMessages() {
        val image = ChatImage("截图", "image/png", "AQIDBA==")
        CodexFixture.create(JSONObject().put("turns", JSONArray().put(JSONArray()).put(JSONArray()))).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            try {
                val first = listOf(system, ChatMessage(Role.USER, "看这张图", images = listOf(image)))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(first)).first())
                val second = first + listOf(ChatMessage(Role.ASSISTANT, "完成"),
                    ChatMessage(Role.USER, "同一张图再看一次", images = listOf(image)))
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(second)).first())
                val recvs = fixture.trace().filter { it.optString("event") == "recv" }
                assertTrue("later messages must not inject history", recvs.none { it.optString("method") == "thread/inject_items" })
                val turnStarts = recvs.filter { it.optString("method") == "turn/start" }
                assertEquals(2, turnStarts.size)
                turnStarts.forEach { turn ->
                    assertEquals(1, Regex("AQIDBA==").findAll(turn.toString()).count())
                }
                assertEquals(2, Regex("AQIDBA==").findAll(recvs.toString()).count())
            } finally {
                session.close()
            }
        }
    }

    @Test fun modelCatalogAndThreadConfigDisableNativeToolsAndInstructions() {
        val scenario = JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("instruction_sources", JSONArray())
        CodexFixture.create(scenario) { config ->
            config.put("mcp_servers", JSONObject().put("extra", JSONObject().put("enabled", true)))
            config.put("plugins", JSONObject().put("helper", JSONObject().put("enabled", true)))
        }.use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "gpt-6.3-astra")
            var catalogPath: String? = null
            try {
                val events = stream(session, request(listOf(system, user)))
                assertEquals(ChatStreamEvent.Content("完成"), events.first())
                val start = fixture.events("start").single()
                val args = start.getJSONArray("args").let { array -> (0 until array.length()).map { array.getString(it) } }
                catalogPath = args.single { it.startsWith("model_catalog_json=") }.substringAfter("=")
                    .removePrefix("\"").removeSuffix("\"")
                assertTrue(args.any { it == "features.shell_tool=false" })
                assertTrue(args.any { it == "features.unified_exec=false" })
                assertTrue(args.any { it == "features.code_mode=false" })
                assertTrue(args.any { it == "features.memories=false" })
                assertTrue(args.any { it == "project_doc_max_bytes=0" })
                assertTrue(args.any { it == "include_environment_context=false" })
                assertTrue(args.any { it == "skills.include_instructions=false" })
                assertTrue(args.any { it == "tools.update_plan.enabled=false" })
                val catalog = JSONObject(File(catalogPath!!).readText()).getJSONArray("models").getJSONObject(0)
                assertEquals("disabled", catalog.getString("shell_type"))
                assertTrue(catalog.isNull("apply_patch_tool_type"))
                assertEquals("direct", catalog.getString("tool_mode"))
                assertFalse(catalog.getBoolean("supports_search_tool"))
                assertTrue(catalog.getJSONArray("input_modalities").toList().containsAll(listOf("text", "image")))
                val thread = fixture.events("thread").single()
                assertEquals("角色提示", thread.getString("baseInstructions"))
                assertEquals("", thread.getString("developerInstructions"))
                assertEquals(0, thread.getJSONArray("environments").length())
                val overrides = thread.getJSONObject("config")
                assertFalse(overrides.getJSONObject("mcp_servers").getJSONObject("extra").getBoolean("enabled"))
                assertFalse(overrides.getJSONObject("plugins").getJSONObject("helper").getBoolean("enabled"))
                assertEquals(1, fixture.events("start").size)
            } finally {
                session.close()
            }
            assertFalse(File(requireNotNull(catalogPath)).exists())
        }
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("instruction_sources", JSONArray().put("C:/project/AGENTS.md"))).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "gpt-6.3-astra")
            try {
                val failure = runCatching { stream(session, request(listOf(system, user))) }.exceptionOrNull()
                assertTrue(failure is ModelFailure)
                assertTrue(fixture.events("turn").isEmpty())
                assertTrue(CodexProcesses.list().isEmpty())
            } finally {
                session.close()
            }
            record("CP01" to "Preparing", "CP03" to "Closing", "CP10" to "Stopped")
        }
    }

    @Test fun unconfirmedExitStaysUnclean() {
        val stuck = object : Process() {
            override fun waitFor(timeout: Long, unit: TimeUnit) = false
            override fun waitFor() = error("unexpected wait")
            override fun destroy() = Unit
            override fun exitValue() = throw IllegalThreadStateException()
            override fun getInputStream(): InputStream = error("unused")
            override fun getErrorStream(): InputStream = error("unused")
            override fun getOutputStream(): OutputStream = error("unused")
        }
        val failure = runCatching { confirmExit(stuck) }.exceptionOrNull()
        assertTrue(failure is ModelFailure)
        assertEquals(ModelFailureKind.CLEANUP_FAILED, (failure as ModelFailure).kind)
        record("CP01" to "Preparing", "CP03" to "Closing", "CP11" to "Unclean")
    }

    @Test fun selectionChangeReapsOldProcessAndCloseReapsReplacement() {
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray()).put(JSONArray()))
            .put("final", "完成")).use { fixture ->
            var model = "sample"
            val selection = SelectingModelSession(
                { RoleModelProfile("codex-subscription", mapOf("codex-subscription" to ModelApi(model = model))) },
                { CodexModelSession(fixture.executable, capabilities, it.model()) },
                { }
            )
            try {
                assertEquals(ChatStreamEvent.Content("完成"), stream(selection, request(listOf(system, ChatMessage(Role.USER, "第一句")))).first())
                val oldPid = CodexProcesses.list().single().pid
                model = "other"
                selection.negotiate(request(listOf(system, ChatMessage(Role.USER, "第二句"))))
                assertFalse("old role process must exit on selection change", alive(oldPid))
                assertTrue(CodexProcesses.list().isEmpty())
                assertEquals(ChatStreamEvent.Content("完成"), stream(selection, request(listOf(system, ChatMessage(Role.USER, "第二句")))).first())
                val newPid = CodexProcesses.list().single().pid
                assertNotEquals(oldPid, newPid)
                selection.close()
                assertFalse("closed role process must exit", alive(newPid))
                assertTrue(CodexProcesses.list().isEmpty())
            } finally {
                runCatching { selection.close() }
            }
        }
    }
}

private class RecordingSpan : com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan {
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
        events.add(type to JSONObject(data.toString()))
        return JSONObject().put("eventType", type)
    }
    override fun prepare(type: String, data: JSONObject, outcome: String, eventId: String, occurredAtUtc: String?): JSONObject =
        JSONObject().put("eventType", type).put("data", JSONObject(data.toString()))
    override fun text(value: String, mimeType: String, name: String) = JSONObject().put("mimeType", mimeType).put("name", name)
    override fun json(value: Any, name: String) = JSONObject().put("name", name)
    override fun blob(bytes: ByteArray, mimeType: String, name: String) =
        JSONObject().put("mimeType", mimeType).put("name", name).put("size", bytes.size)
    override fun openTextCapture(name: String, mimeType: String) = object : com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticCapture {
        override fun append(chunk: String) = Unit
        override fun interrupted(reason: String) = Unit
        override fun finish() = JSONObject()
    }
    override fun failure(type: String, error: Throwable, data: JSONObject, outcome: String): JSONObject {
        events.add(type to JSONObject(data.toString()).put("error", error.message))
        return JSONObject().put("eventType", type)
    }
}
