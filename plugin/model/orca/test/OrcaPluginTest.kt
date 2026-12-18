package com.mindtravel.reduction.plugin.model.orca

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class OrcaPluginTest {
    private val system = ChatMessage(Role.SYSTEM, "worker instructions that name host tools")
    private val ticket = ChatMessage(Role.USER, """{"ticket_id":"t1","title":"修好失败的测试"}""")

    private fun input(messages: List<ChatMessage>, span: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null, signal: CancelSignal = CancelSignal()) =
        ModelInput(messages, listOf(ToolSpec("orchestrator_report", "report", emptyList())),
            cancellation = signal, diagnostic = span)

    private fun answer(session: ModelSession, input: ModelInput): String {
        val events = mutableListOf<ChatStreamEvent>()
        session.stream(input) { events += it }
        assertEquals(ChatStreamEvent.Finished("stop"), events[events.size - 2])
        assertEquals(ChatStreamEvent.Done, events.last())
        return events.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text }
    }

    private fun open(fixture: OrcaFixture, agent: String = "codex") =
        fixture.plugin().open(agent, OrcaPlugin.CAPABILITIES, fixture.workspace)

    @Test fun registersAsWholeTaskSubscriptionPlugin() {
        val plugin = PluginHost.shared().all(SubscriptionModelPlugin::class.java).single { it.id == "orca" }
        assertEquals("orca", plugin.provider)
        assertTrue(plugin.runsWholeTask)
        assertTrue(plugin.keepsSessionAcrossTurns)
        assertNull(plugin.agent)
    }

    @Test fun listsInstalledAssistantsUnlessOrcaReportsThemSignedOut() {
        OrcaFixture.create().use { fixture ->
            val found = fixture.plugin().discover(CancelSignal())
            assertTrue(found.available)
            // codex: signed in; claude: Orca reports it needs a sign-in; dsh: no account entry, signs in itself.
            assertEquals(setOf("codex", "dsh", "dsh:${OrcaFixture.FLASH}", "dsh:${OrcaFixture.PRO}"), found.models.keys)
            assertEquals("经 Orca 的 Codex", found.labels["codex"])
            assertEquals("经 Orca 的 DeepSeek Harness", found.labels["dsh"])
            assertEquals("经 Orca 的 DeepSeek Harness · DeepSeek-V4.1-Flash (DeepSeek Account)（默认）", found.labels["dsh:${OrcaFixture.FLASH}"])
            assertEquals("1.4.313", found.version)
            assertEquals("", found.account)
            assertFalse(found.models.getValue("codex").tools)
        }
    }

    @Test fun signInIsReadFromOrcaOnlyWhereOrcaChecksIt() {
        fun entry() = JSONObject().put("accounts", JSONArray()).put("activeAccountId", JSONObject.NULL)
        val accounts = JSONObject()
            .put("signed-in", entry().put("systemDefault", JSONObject().put("hasAuth", true)))
            .put("with-account", entry().put("accounts", JSONArray().put(JSONObject().put("id", "a1"))))
            .put("signed-out", entry().put("systemDefault", JSONObject().put("hasAuth", false)))
            .put("needs-sign-in", entry().put("systemDefaultNeedsSignIn", "missing"))
            .put("orca-accounts-only", entry())
            .put("broken", "not an object")
        assertTrue(OrcaPlugin.signedIn(accounts, "signed-in"))
        assertTrue(OrcaPlugin.signedIn(accounts, "with-account"))
        assertFalse(OrcaPlugin.signedIn(accounts, "signed-out"))
        assertFalse(OrcaPlugin.signedIn(accounts, "needs-sign-in"))
        assertFalse(OrcaPlugin.signedIn(accounts, "broken"))
        // No entry, or only Orca's own optional accounts: the assistant manages its sign-in.
        assertTrue(OrcaPlugin.signedIn(accounts, "dsh"))
        assertTrue(OrcaPlugin.signedIn(accounts, "orca-accounts-only"))
    }

    @Test fun modelListsAreCachedAcrossDiscoveriesAndBindings() {
        OrcaFixture.create().use { fixture ->
            val plugin = OrcaPlugin(fixture.environment)
            plugin.discover(CancelSignal())
            plugin.bind("p", fixture.environment).discover(CancelSignal())
            plugin.bind("q", fixture.environment).validate("dsh", "high")
            assertEquals(1, fixture.calls("agent models --agent dsh").size)
            // A failed list is remembered too, so a slow or unsupported assistant is not asked on every refresh.
            assertEquals(1, fixture.calls("agent models --agent codex").size)
        }
        OrcaFixture.create().use { fixture ->
            val brief = OrcaPlugin(fixture.environment, OrcaTiming(modelMillis = 0, missMillis = 0))
            brief.discover(CancelSignal()); brief.discover(CancelSignal())
            assertEquals(2, fixture.calls("agent models --agent dsh").size)
        }
    }

    @Test fun validatesModelsAndEffortsAgainstWhatOrcaLists() {
        OrcaFixture.create().use { fixture ->
            val plugin = fixture.plugin()
            plugin.validate("codex", null)
            plugin.validate("dsh", null)
            assertTrue("an earlier release's saved choice needs no model list", fixture.calls("agent models").isEmpty())
            plugin.validate("dsh:${OrcaFixture.PRO}", null)
            plugin.validate("dsh:${OrcaFixture.PRO}", "max")
            plugin.validate("dsh", "low")
            fun refused(model: String, effort: String?) = runCatching { plugin.validate(model, effort) }.exceptionOrNull()?.message
            assertTrue(refused("dsh", "medium")!!.contains("off、low、high、max"))
            assertTrue(refused("dsh:[\"nope\"]", null)!!.contains("没有为这个助手列出"))
            assertTrue(refused("codex", "high")!!.contains("无法向 Orca 确认"))
            assertEquals("Orca 助手名称无效", refused("Not An Agent", null))
            assertEquals("Orca 助手名称无效", refused("dsh:", null))
            assertEquals("Orca 助手名称无效", refused("dsh:model\nline", null))
        }
    }

    @Test fun launchesWithTheChosenModelAndEffort() {
        fun launched(model: String, effort: String?): List<String> = OrcaFixture.create().use { fixture ->
            val session = fixture.plugin().open(model, OrcaPlugin.CAPABILITIES, fixture.workspace, effort)
            answer(session, input(listOf(system, ticket)))
            val launch = fixture.calls("agent launch").single()
            assertEquals("dsh", launch[launch.indexOf("--agent") + 1])
            launch
        }
        fun value(launch: List<String>, flag: String) = launch.indexOf(flag).takeIf { it >= 0 }?.let { launch[it + 1] }
        val chosen = launched("dsh:${OrcaFixture.PRO}", "high")
        assertEquals(OrcaFixture.PRO, value(chosen, "--model"))
        assertEquals("high", value(chosen, "--effort"))
        val modelOnly = launched("dsh:${OrcaFixture.PRO}", null)
        assertEquals(OrcaFixture.PRO, value(modelOnly, "--model"))
        assertNull(value(modelOnly, "--effort"))
        // Orca takes an effort only with a model, so an effort alone names the default model.
        val effortOnly = launched("dsh", "low")
        assertEquals(OrcaFixture.FLASH, value(effortOnly, "--model"))
        assertEquals("low", value(effortOnly, "--effort"))
        val bare = launched("dsh", null)
        assertNull(value(bare, "--model"))
        assertNull(value(bare, "--effort"))
    }

    @Test fun orcaNotRunningOrNobodySignedInGivesOneClearReason() {
        OrcaFixture.create(JSONObject().put("running", false)).use { fixture ->
            val found = fixture.plugin().discover(CancelSignal())
            assertFalse(found.available)
            assertTrue(found.models.isEmpty())
            assertTrue(found.reason, found.reason.contains("Orca 没有运行"))
            val failure = runCatching { answer(open(fixture), input(listOf(system, ticket))) }.exceptionOrNull()
            assertTrue(failure is ModelFailure && failure.message!!.contains("Orca 没有运行"))
            assertTrue(fixture.calls("agent launch").isEmpty())
        }
        val signedOut = JSONObject().put("codex", JSONObject().put("accounts", JSONArray())
            .put("activeAccountId", JSONObject.NULL).put("systemDefault", JSONObject().put("hasAuth", false)))
            .put("claude", JSONObject().put("accounts", JSONArray()).put("activeAccountId", JSONObject.NULL).put("systemDefaultNeedsSignIn", "missing"))
        val agents = JSONArray().put(OrcaFixture.agents().getJSONObject(0)).put(OrcaFixture.agents().getJSONObject(1))
        OrcaFixture.create(JSONObject().put("accounts", signedOut).put("agents", agents)).use { fixture ->
            val found = fixture.plugin().discover(CancelSignal())
            assertFalse(found.available)
            assertEquals("signed_out", found.login)
            assertTrue(found.reason.contains("没有已登录"))
        }
        assertFalse(OrcaPlugin(mapOf(OrcaInstall.OVERRIDE to "/nonexistent/orca.exe")).installed)
    }

    @Test fun launchesInPlaceOnTheTicketFolderAndReturnsTheLastAssistantMessage() {
        OrcaFixture.create().use { fixture ->
            val span = RecordingSpan()
            val text = answer(open(fixture), input(listOf(system, ticket), span))
            assertEquals("已修好 wordcount.py。", text)
            val add = fixture.calls("repo add").single()
            assertEquals(fixture.workspace.path, add[add.indexOf("--path") + 1])
            assertEquals("git", add[add.indexOf("--kind") + 1])
            val launch = fixture.calls("agent launch").single()
            assertEquals("id:repo-1::" + fixture.workspace.path, launch[launch.indexOf("--worktree") + 1])
            assertEquals("chat", launch[launch.indexOf("--surface") + 1])
            assertFalse("the assistant picks its own model", "--model" in launch)
            val prompt = launch[launch.indexOf("--prompt") + 1]
            assertTrue(prompt.contains("修好失败的测试"))
            assertFalse("host instructions are not handed over", prompt.contains("worker instructions"))
            assertFalse("nothing to hand over on a new ticket", prompt.contains("Earlier"))
            assertTrue(fixture.calls("worktree").isEmpty())
            val steps = span.events.filter { it.first == "model.delegate_progress" }.map { it.second }
            assertEquals(listOf("running", "completed"), steps.filter { it.getString("kind") == "tool" }.map { it.getString("state") })
            assertTrue(steps.any { it.optString("text") == "先看看测试。" })
        }
    }

    @Test fun reusesARegisteredFolderAndRegistersAPlainFolderAsFolder() {
        OrcaFixture.create(git = false).use { fixture ->
            answer(open(fixture), input(listOf(system, ticket)))
            assertEquals("folder", fixture.calls("repo add").single().let { it[it.indexOf("--kind") + 1] })
        }
        val listed = OrcaFixture.create()
        listed.use { fixture ->
            val windowsStyle = fixture.workspace.path + "/"
            java.io.File(fixture.folder, "scenario.json").let { file ->
                file.writeText(JSONObject(file.readText()).put("repos", JSONArray().put(JSONObject().put("id", "known")
                    .put("path", windowsStyle).put("kind", "git"))).toString())
            }
            answer(open(fixture), input(listOf(system, ticket)))
            assertTrue(fixture.calls("repo add").isEmpty())
            val launch = fixture.calls("agent launch").single()
            assertEquals("id:known::$windowsStyle", launch[launch.indexOf("--worktree") + 1])
        }
    }

    @Test fun followUpGoesToTheSameChat() {
        OrcaFixture.create(JSONObject().put("turns", JSONArray().put(OrcaFixture.turn("第一轮完成")).put(OrcaFixture.turn("第二轮完成")))).use { fixture ->
            val session = open(fixture)
            assertEquals("第一轮完成", answer(session, input(listOf(system, ticket))))
            val next = listOf(system, ticket, ChatMessage(Role.ASSISTANT, "第一轮完成"), ChatMessage(Role.USER, "再跑一遍测试"))
            assertEquals("第二轮完成", answer(session, input(next)))
            assertEquals(1, fixture.calls("agent launch").size)
            val send = fixture.calls("agent send").single()
            assertTrue(send[send.indexOf("--text") + 1].endsWith("再跑一遍测试"))
            assertFalse("--now" in send)
            val rewritten = runCatching { answer(session, input(listOf(system, ChatMessage(Role.USER, "另一件事")))) }.exceptionOrNull()
            assertEquals(ModelFailureKind.CONTINUATION_MISMATCH, (rewritten as ModelFailure).kind)
        }
    }

    @Test fun aNewChatOnATicketWithEarlierRepliesHandsThemOverOnce() {
        OrcaFixture.create(JSONObject().put("turns", JSONArray().put(OrcaFixture.turn("测试补好了")).put(OrcaFixture.turn("又跑了一遍")))).use { fixture ->
            val session = open(fixture, "dsh")
            val earlier = ChatMessage(Role.ASSISTANT, "已改好 wordcount.py，还没有补测试。")
            val toolCall = ChatMessage(Role.ASSISTANT, "")
            val history = listOf(system, ticket, toolCall, earlier, ChatMessage(Role.USER, "请补上测试"))
            assertEquals("测试补好了", answer(session, input(history)))
            val prompt = fixture.calls("agent launch").single().let { it[it.indexOf("--prompt") + 1] }
            assertTrue(prompt, prompt.contains("Earlier sessions already worked on this task"))
            val order = listOf("修好失败的测试", "[Earlier reply]\n已改好 wordcount.py，还没有补测试。", "请补上测试").map(prompt::indexOf)
            assertTrue(prompt, order.all { it >= 0 } && order == order.sorted())
            assertEquals("an empty reply is not handed over", 1, Regex("\\[Earlier reply]\\n").findAll(prompt).count())
            // The open chat already has its replies: a follow-up sends only the new message.
            answer(session, input(history + listOf(ChatMessage(Role.ASSISTANT, "测试补好了"), ChatMessage(Role.USER, "再跑一遍"))))
            val send = fixture.calls("agent send").single().let { it[it.indexOf("--text") + 1] }
            assertFalse(send, send.contains("Earlier"))
            assertTrue(send.endsWith("再跑一遍"))
        }
    }

    @Test fun handoverKeepsTheLastFewRepliesShort() {
        val replies = (1..6).flatMap { listOf(ChatMessage(Role.ASSISTANT, "第${it}次回复" + "长".repeat(if (it == 6) 3_000 else 0)),
            ChatMessage(Role.USER, "第${it}次追问")) }
        val text = com.mindtravel.reduction.runtime.model.TaskHandover.text(listOf(system, ticket) + replies)
        assertTrue(text.contains("[Earlier reply] (2 older replies left out)"))
        assertFalse(text.contains("第1次回复"))
        assertFalse(text.contains("第2次回复"))
        assertTrue(text.contains("第3次回复") && text.contains("第1次追问"))
        assertTrue(text.contains("长".repeat(1_400) + "…"))
        assertFalse(text.contains("长".repeat(1_600)))
        assertFalse(text.contains("worker instructions"))
        // Without earlier replies the first turn is the plain messages, as before.
        assertEquals(ticket.content, com.mindtravel.reduction.runtime.model.TaskHandover.text(listOf(system, ticket)))
    }

    @Test fun unknownLaunchThatStartedIsAdoptedWithoutRetry() {
        OrcaFixture.create(JSONObject().put("launch", "unknown_started")).use { fixture ->
            assertEquals("已修好 wordcount.py。", answer(open(fixture), input(listOf(system, ticket))))
            assertEquals(1, fixture.calls("agent launch").size)
            assertEquals(1, fixture.state().getInt("launches"))
            assertEquals(1, fixture.state().getJSONObject("sessions").length())
        }
    }

    @Test fun unknownLaunchThatDidNotStartIsRetriedOnceByOperationId() {
        OrcaFixture.create(JSONObject().put("launch", "unknown_lost")).use { fixture ->
            val span = RecordingSpan()
            assertEquals("已修好 wordcount.py。", answer(open(fixture), input(listOf(system, ticket), span)))
            val launches = fixture.calls("agent launch")
            assertEquals(2, launches.size)
            assertFalse("--retry-launch" in launches[0])
            assertEquals("op-1", launches[1][launches[1].indexOf("--retry-launch") + 1])
            assertEquals(launches[0], launches[1].dropLast(3) + launches[1].last())
            assertEquals(1, fixture.state().getJSONObject("sessions").length())
            assertTrue(span.events.any { it.first == "model.delegate_retry" })
        }
    }

    @Test fun cancellingTheTicketSteersTheChatToHalt() {
        val endless = JSONArray().put(JSONObject().put("add", OrcaFixture.tool("shell", "running")))
        OrcaFixture.create(JSONObject().put("turns", JSONArray().put(endless))).use { fixture ->
            val signal = CancelSignal()
            val span = object : RecordingSpanDelegate() {
                override fun seen(type: String) { if (type == "model.delegate_progress") signal.cancel() }
            }
            val failure = runCatching { answer(open(fixture), input(listOf(system, ticket), span, signal)) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is CancellationException)
            val halt = fixture.calls("agent send").single()
            assertTrue("--now" in halt)
            assertEquals("orca_session_id:sess-1", halt[halt.indexOf("--id") + 1])
        }
    }

    @Test fun silenceBeyondTheLimitFails() {
        val silent = JSONArray().put(JSONObject().put("add", OrcaFixture.said("想一想")))
        OrcaFixture.create(JSONObject().put("turns", JSONArray().put(silent))).use { fixture ->
            val plugin = OrcaPlugin(fixture.environment, OrcaTiming(pollMillis = 10, idleMillis = 300))
            val session = plugin.open("codex", OrcaPlugin.CAPABILITIES, fixture.workspace)
            val failure = runCatching { answer(session, input(listOf(system, ticket))) }.exceptionOrNull()
            assertTrue(failure is ModelFailure && failure.message!!.contains("没有进展"))
        }
    }

    @Test fun theOpenedSessionTellsTheHostItRunsTheWholeTask() {
        OrcaFixture.create().use { fixture ->
            com.mindtravel.reduction.runtime.model.LocalModelCatalog(fixture.plugin()).open("codex", fixture.workspace).use { session ->
                assertTrue("the host reports the result for a whole-task worker", session.runsWholeTask)
                assertTrue(session.reusableAcrossTurns)
            }
        }
    }

    @Test fun anAssistantWaitingForAPersonIsAFailureWithItsReasonNotAResult() {
        for (stuck in listOf("blocked", "waiting")) {
            val turn = JSONArray().put(JSONObject().put("add", OrcaFixture.said("需要你批准运行 rm。")))
                .put(JSONObject().put("state", stuck))
            OrcaFixture.create(JSONObject().put("turns", JSONArray().put(turn))).use { fixture ->
                val failure = runCatching { answer(open(fixture), input(listOf(system, ticket))) }.exceptionOrNull()
                assertTrue(failure.toString(), failure is ModelFailure && failure.kind == ModelFailureKind.PROVIDER_FAILURE)
                assertTrue(failure!!.message, failure.message!!.contains("等人处理") && failure.message!!.contains("需要你批准运行 rm。"))
            }
        }
    }

    @Test fun anAssistantThatEndsWithoutAReplyFails() {
        val turn = JSONArray().put(JSONObject().put("add", OrcaFixture.tool("shell", "completed")))
            .put(JSONObject().put("state", "done"))
        OrcaFixture.create(JSONObject().put("turns", JSONArray().put(turn))).use { fixture ->
            val failure = runCatching { answer(open(fixture), input(listOf(system, ticket))) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is ModelFailure && failure.message!!.contains("没有回复"))
        }
    }

    @Test fun refusesRolesThatMustCallHostTools() {
        OrcaFixture.create().use { fixture ->
            val required = input(listOf(system, ticket)).copy(requirement = ToolRequirement.REQUIRED)
            val failure = runCatching { open(fixture).negotiate(required) }.exceptionOrNull()
            assertEquals(ModelFailureKind.UNSUPPORTED, (failure as ModelFailure).kind)
        }
    }

    @Test fun quotesWindowsArgumentsByCommandLineRules() {
        assertEquals("\"\"", OrcaCli.windowsArgument(""))
        assertEquals("\"a b\"", OrcaCli.windowsArgument("a b"))
        assertEquals("\"say \\\"hi\\\" & exit\"", OrcaCli.windowsArgument("say \"hi\" & exit"))
        assertEquals("\"C:\\dir\\\\\"", OrcaCli.windowsArgument("C:\\dir\\"))
        assertEquals("\"a\\\\\\\"b\"", OrcaCli.windowsArgument("a\\\"b"))
        assertEquals("\"line1\nline2\"", OrcaCli.windowsArgument("line1\nline2"))
        assertTrue(OrcaSession.samePath("C:/Users/x/proj", "c:\\users\\x\\proj\\"))
        assertFalse(OrcaSession.samePath("/tmp/a", "/tmp/A"))
    }
}

/** A recording span that lets a test react to an event as it is written. */
internal abstract class RecordingSpanDelegate : com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan by RecordingSpan() {
    abstract fun seen(type: String)
    override fun event(type: String, data: JSONObject, outcome: String, eventId: String?, occurredAtUtc: String?): JSONObject? {
        seen(type); return JSONObject()
    }
}
