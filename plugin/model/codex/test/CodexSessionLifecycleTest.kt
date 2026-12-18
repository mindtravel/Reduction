package com.mindtravel.reduction.plugin.model.codex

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

    /**
     * Seen on 0.179: the first turn of a process spends its time on WebSocket retries before the
     * HTTPS fallback. Each retry is a protocol message, so the wait outlasts the silence limit
     * without failing, and the trace says where the time went.
     */
    @Test fun transportRetriesBeforeTheFirstAnswerAreRecordedAndDoNotCountAsSilence() {
        val span = RecordingSpan()
        CodexFixture.create(JSONObject().put("turns", JSONArray().put(JSONArray()).put(JSONArray()))
            .put("transport_retries", 5).put("transport_retry_gap_ms", 200)).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample", progressTimeoutMillis = 600)
            try {
                val first = listOf(system, user)
                val started = System.nanoTime()
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(first).copy(diagnostic = span)).first())
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                assertTrue("retries together must outlast the silence limit: $elapsed", elapsed > 600)
                val notices = span.events.filter { it.first == "model.transport_notice" }.map { it.second }
                assertEquals(listOf("retry", "retry", "retry", "retry", "warning"), notices.map { it.getString("kind") })
                assertTrue(notices.first().getString("message").startsWith("Reconnecting... 2/5"))
                assertTrue(notices.last().getString("message").contains("HTTPS"))
                assertTrue(notices.last().getLong("elapsedMs") >= notices.first().getLong("elapsedMs"))
                // The fallback stays with the process, so the next turn reports nothing.
                val second = first + ChatMessage(Role.ASSISTANT, "完成") + ChatMessage(Role.USER, "第二句")
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(second).copy(diagnostic = span)).first())
                assertEquals(5, span.events.count { it.first == "model.transport_notice" })
                assertEquals(1, fixture.events("start").size)
            } finally {
                session.close()
            }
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

    private fun runVersionCase(handshake: String, cli: String): Triple<Result<List<ChatStreamEvent>>, Int, Int> {
        var versionEvents = 0
        var threadEvents = 0
        val result = CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("user_agent", handshake)
            .put("cli_version", cli)).use { fixture ->
            runCatching {
                CodexModelSession(fixture.executable, capabilities, "sample").use { session ->
                    stream(session, request(listOf(system, ChatMessage(Role.USER, "一句"))))
                }
            }.also {
                versionEvents = fixture.events("version").size
                threadEvents = fixture.events("thread").size
                if (it.isFailure) assertTrue(fixture.events("turn").isEmpty())
                assertTrue(CodexProcesses.list().isEmpty())
            }
        }
        return Triple(result, versionEvents, threadEvents)
    }

    @Test fun versionCheckPrefersHandshakeThenCommandLineAndRefusesOldVersions() {
        val oldHandshake = runVersionCase("codex-cli 0.171.0", "codex-cli 0.178.0")
        val failure = oldHandshake.first.exceptionOrNull()
        assertTrue(failure is ModelFailure)
        assertEquals(ModelFailureKind.UNSUPPORTED, (failure as ModelFailure).kind)
        assertTrue(failure.message.orEmpty().contains("Codex 版本太旧，需要升级到 0.177.4"))
        assertEquals("handshake version takes priority over --version", 0, oldHandshake.second)
        assertEquals(0, oldHandshake.third)

        val oldFallback = runVersionCase("fixture", "codex-cli 0.171.0")
        assertTrue(oldFallback.first.exceptionOrNull() is ModelFailure)
        assertEquals("unparseable handshake falls back to --version", 1, oldFallback.second)
        assertEquals(0, oldFallback.third)

        val newFallback = runVersionCase("fixture", "codex-cli 0.178.0-alpha.5")
        assertTrue(newFallback.first.isSuccess)
        assertEquals(1, newFallback.second)
        assertEquals(1, newFallback.third)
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
                assertFalse("startup must not carry a version-specific feature list", args.contains("-c"))
                val thread = fixture.events("thread").single()
                val overrides = thread.getJSONObject("config")
                catalogPath = overrides.getString("model_catalog_json")
                assertTrue(overrides.getJSONObject("features").getBoolean("shell_tool") == false)
                assertTrue(overrides.getJSONObject("features").getBoolean("code_mode") == false)
                assertTrue(overrides.getJSONObject("features").getBoolean("memories") == false)
                assertTrue(overrides.getJSONObject("features").getBoolean("plugins") == false)
                assertTrue(overrides.getJSONObject("features").getBoolean("apps") == false)
                assertTrue(overrides.getJSONObject("features").getBoolean("mcp_2026_07_28") == false)
                assertEquals(0, overrides.getInt("project_doc_max_bytes"))
                assertEquals(false, overrides.getBoolean("include_environment_context"))
                assertEquals(false, overrides.getJSONObject("skills").getBoolean("include_instructions"))
                assertEquals(false, overrides.getJSONObject("tools").getJSONObject("update_plan").getBoolean("enabled"))
                val catalog = JSONObject(File(catalogPath!!).readText()).getJSONArray("models").getJSONObject(0)
                assertEquals("disabled", catalog.getString("shell_type"))
                assertTrue(catalog.isNull("apply_patch_tool_type"))
                assertEquals("direct", catalog.getString("tool_mode"))
                assertFalse(catalog.getBoolean("supports_search_tool"))
                assertTrue(catalog.getJSONArray("input_modalities").toList().containsAll(listOf("text", "image")))
                assertEquals("角色提示", thread.getString("baseInstructions"))
                assertEquals("", thread.getString("developerInstructions"))
                assertEquals(0, thread.getJSONArray("environments").length())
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

    private fun featureCatalog(vararg stages: Pair<String, String>): JSONArray = JSONArray(stages.map { (name, stage) ->
        JSONObject().put("name", name).put("stage", stage).put("enabled", stage != "removed")
            .put("defaultEnabled", stage != "removed")
    })

    private fun threadConfig(fixture: CodexFixture) = fixture.events("thread").single().getJSONObject("config")

    @Test fun isolationUsesOnlyTheKeysPresentInEachVersion() {
        val oldFeatures = listOf(
            "shell_tool", "unified_exec", "unified_exec_tty", "view_image", "sleep_tool",
            "web_search_request", "web_search_cached", "web_search_indexed_default", "standalone_web_search",
            "hooks", "memories", "memory_tool", "chronicle", "remote_control",
            "browser_use", "computer_use", "image_generation", "apps", "plugins",
            "remote_plugin", "plugin_hooks", "multi_agent", "multi_agent_v2", "multi_agent_mode",
            "js_repl", "js_repl_tools_only", "code_mode", "code_mode_only", "config_tools",
            "request_permissions_tool", "exec_permission_approvals", "write_stdin_approval",
            "goals", "token_budget", "current_time_reminder", "tool_suggest", "recommended_plugins",
            "default_mode_request_user_input", "send_async_message", "send_message_to_user_async",
            "defer_async_user_messaging", "defer_environment_context", "per_environment_context",
            "stable_environment_tools", "deferred_executor", "multi_agent_v2_dynamic_tools",
            "agent_message_board", "agent_message_board_mcp", "skill_mcp_dependency_install"
        )
        val oldScenario = JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("feature_catalog", JSONArray(oldFeatures.map { name ->
                JSONObject().put("name", name).put("stage", "stable").put("enabled", true).put("defaultEnabled", true)
            }))
        CodexFixture.create(oldScenario) { config ->
            val features = JSONObject()
            for (name in oldFeatures) features.put(name, true)
            config.put("features", features)
            for (name in listOf("apps", "browser_use", "computer_use", "hooks", "goals",
                "experimental_use_unified_exec_tool", "allow_login_shell")) config.remove(name)
        }.use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            try {
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(listOf(system, user))).first())
                val overrides = threadConfig(fixture)
                val features = overrides.getJSONObject("features")
                assertTrue(features.getBoolean("shell_tool") == false)
                assertTrue(features.getBoolean("view_image") == false)
                assertTrue(features.getBoolean("browser_use") == false)
                assertTrue(features.getBoolean("code_mode") == false)
                assertTrue(features.getBoolean("memories") == false)
                assertFalse("new-only feature must not be sent to 0.177", features.has("mcp_2026_07_28"))
                assertFalse("removed top-level key must not be sent", overrides.has("browser_use"))
                val configuredKeys = JSONObject(File(fixture.folder, "fixture_config.json").readText())
                    .getJSONObject("config").keys().asSequence().toSet()
                for (key in overrides.keys()) assertTrue("unexpected key $key", key in configuredKeys)
                for (key in features.keys()) assertTrue("feature not in 0.177 catalog: $key", key in oldFeatures)
                assertEquals(0, overrides.getInt("project_doc_max_bytes"))
            } finally {
                session.close()
            }
        }
        val newCatalog = featureCatalog(
            "shell_tool" to "stable", "unified_exec_tty" to "stable", "view_image" to "stable",
            "sleep_tool" to "stable", "memories" to "stable", "browser_use" to "stable", "computer_use" to "stable",
            "image_generation" to "stable", "hooks" to "stable", "goals" to "stable",
            "apps" to "stable", "plugins" to "stable", "remote_plugin" to "stable",
            "tool_suggest" to "stable", "multi_agent" to "deprecated", "code_mode" to "underDevelopment",
            "config_tools" to "underDevelopment", "mcp_2026_07_28" to "underDevelopment",
            "mcp_connection_sharing" to "stable", "js_repl" to "removed", "remote_control" to "removed",
            "skill_mcp_dependency_install" to "stable", "request_permissions_tool" to "underDevelopment",
            "write_stdin_approval" to "stable", "browser_use_full_cdp_access" to "stable"
        )
        val newScenario = JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("feature_catalog", newCatalog)
        CodexFixture.create(newScenario) { config ->
            val features = JSONObject()
            for (name in listOf("memories", "js_repl", "remote_control", "remote_plugin", "tool_suggest",
                "mcp_connection_sharing", "mcp_lazy_stdio_startup", "mcp_shared_repl_cwd")) features.put(name, true)
            config.put("features", features)
        }.use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            try {
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(listOf(system, user))).first())
                val overrides = threadConfig(fixture)
                val features = overrides.getJSONObject("features")
                assertTrue(features.getBoolean("shell_tool") == false)
                assertTrue(features.getBoolean("browser_use") == false)
                assertTrue(features.getBoolean("mcp_2026_07_28") == false)
                assertTrue(features.getBoolean("code_mode") == false)
                assertTrue(features.getBoolean("memories") == false)
                assertFalse("removed feature is absent capability and not written", features.has("js_repl"))
                val configuredKeys = CodexFixture.config().keys().asSequence().toSet()
                for (key in overrides.keys()) assertTrue("unexpected key $key", key == "features" || key in configuredKeys)
            } finally {
                session.close()
            }
        }
    }

    @Test fun missingRequiredCapabilityKeyRefusesToStartTheThread() {
        CodexFixture.create(JSONObject().put("turns", JSONArray().put(JSONArray()))) { config ->
            config.remove("project_doc_max_bytes")
        }.use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            try {
                val failure = runCatching { stream(session, request(listOf(system, user))) }.exceptionOrNull()
                assertTrue(failure is ModelFailure)
                assertEquals(ModelFailureKind.PROVIDER_FAILURE, (failure as ModelFailure).kind)
                assertTrue(failure.message.orEmpty().contains("项目说明"))
                assertTrue(fixture.events("thread").isEmpty())
                assertTrue(fixture.events("turn").isEmpty())
                assertTrue(CodexProcesses.list().isEmpty())
            } finally {
                session.close()
            }
        }
    }

    @Test fun unconfirmedFeatureDisableFailsBeforeTheTurn() {
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("ignore_thread_features", true)).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            try {
                val failure = runCatching { stream(session, request(listOf(system, user))) }.exceptionOrNull()
                assertTrue(failure is ModelFailure)
                assertTrue((failure as? ModelFailure)?.message.orEmpty().contains("Codex 功能未关闭"))
                assertTrue(fixture.events("turn").isEmpty())
                assertTrue(CodexProcesses.list().isEmpty())
            } finally {
                session.close()
            }
        }
    }

    @Test fun removedCapabilityIsAcceptedWithServerEvidence() {
        val base = featureCatalog(
            "shell_tool" to "stable", "view_image" to "stable", "browser_use" to "stable",
            "computer_use" to "stable", "image_generation" to "removed", "defer_image_generation" to "removed",
            "apps" to "stable", "plugins" to "stable", "remote_plugin" to "stable",
            "mcp_2026_07_28" to "stable", "skill_mcp_dependency_install" to "stable",
            "write_stdin_approval" to "stable", "hooks" to "stable", "code_mode" to "stable",
            "tool_suggest" to "stable", "goals" to "stable", "multi_agent" to "stable"
        )
        CodexFixture.create(JSONObject()
            .put("turns", JSONArray().put(JSONArray()))
            .put("feature_catalog", base)).use { fixture ->
            val session = CodexModelSession(fixture.executable, capabilities, "sample")
            try {
                assertEquals(ChatStreamEvent.Content("完成"), stream(session, request(listOf(system, user))).first())
                val features = threadConfig(fixture).getJSONObject("features")
                assertFalse("removed image generation capability is not written as a flag", features.has("image_generation"))
            } finally {
                session.close()
            }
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
