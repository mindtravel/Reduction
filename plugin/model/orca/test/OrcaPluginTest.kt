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

    @Test fun listsOnlyInstalledAssistantsOrcaReportsSignedIn() {
        OrcaFixture.create().use { fixture ->
            val found = fixture.plugin().discover(CancelSignal())
            assertTrue(found.available)
            assertEquals(setOf("codex"), found.models.keys)
            assertEquals("经 Orca 的 Codex", found.labels["codex"])
            assertEquals("1.4.313", found.version)
            assertEquals("", found.account)
            assertFalse(found.models.getValue("codex").tools)
        }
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
        OrcaFixture.create(JSONObject().put("accounts", JSONObject().put("codex", JSONObject().put("accounts", JSONArray())
            .put("activeAccountId", JSONObject.NULL).put("systemDefault", JSONObject().put("hasAuth", false))))).use { fixture ->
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
