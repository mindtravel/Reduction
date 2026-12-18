package com.mindtravel.reduction.plugin.model.orca

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.model.AgentSessionAction
import com.mindtravel.reduction.runtime.model.AgentSessionDirectory
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OrcaSessionsTest {
    private val signal = CancelSignal()

    /** The person's own chat and terminal agent in a registered folder, and a terminal that has not reported yet. */
    private fun fixture(): OrcaFixture {
        val fixture = OrcaFixture.create(JSONObject().put("turns", JSONArray().put(OrcaFixture.turn("第一轮完成。")).put(OrcaFixture.turn("第二轮完成。"))))
        val scenario = JSONObject(java.io.File(fixture.folder, "scenario.json").readText())
        val worktree = "repo-1::" + fixture.workspace.path
        scenario.put("repos", JSONArray().put(JSONObject().put("id", "repo-1").put("path", fixture.workspace.path).put("kind", "git")))
        scenario.put("sessions", JSONObject()
            .put("mine-1", person("dsh", "chat", worktree, 3000))
            .put("term-1", person("codex", "terminal", worktree, 2000)))
        scenario.put("terminals", JSONArray().put(JSONObject().put("kind", "terminal").put("agent", "opencode")
            .put("state", "working").put("title", "opencode").put("paneKey", "pane-7").put("updatedAt", 1000)))
        java.io.File(fixture.folder, "scenario.json").writeText(scenario.toString())
        return fixture
    }

    private fun person(agent: String, kind: String, worktree: String, at: Long) = JSONObject().put("agent", agent).put("kind", kind)
        .put("title", "我自己开的").put("state", "done").put("turn", 99).put("step", 0).put("worktreeId", worktree).put("updatedAt", at)
        .put("entries", JSONArray()
            .put(JSONObject().put("kind", "message").put("role", "user").put("text", "把 wordcount 修好"))
            .put(OrcaFixture.tool("shell", "completed"))
            .put(OrcaFixture.said("改了 wordcount.py 第 2 行。")))

    private fun sessions(fixture: OrcaFixture) = requireNotNull(fixture.plugin().sessions)

    @Test fun listsThePersonsOwnSessionsWithWhatEachAllows() {
        fixture().use { fixture ->
            val listed = sessions(fixture).list(signal).associateBy { it.id }
            val chat = listed.getValue("mine-1")
            assertEquals("dsh", chat.agent)
            assertEquals(fixture.workspace.path, chat.folder)
            assertEquals("改了 wordcount.py 第 2 行。", chat.latest)
            assertEquals(AgentSessionAction.entries.toSet(), chat.actions)
            assertEquals(setOf(AgentSessionAction.READ, AgentSessionAction.HAND_OFF), listed.getValue("term-1").actions)
            // A terminal that never reported is listed by its pane, and nothing can be done to it from here.
            assertEquals(emptySet<AgentSessionAction>(), listed.getValue("pane:pane-7").actions)
            assertEquals("", listed.getValue("pane:pane-7").folder)
        }
    }

    @Test fun readsSendsAndStopsAChatButNotATerminal() {
        fixture().use { fixture ->
            val orca = sessions(fixture)
            val read = orca.read("mine-1", 20, signal)
            assertEquals(listOf("message", "tool", "message"), read.map { it.kind })
            assertEquals("shell", read[1].text)
            orca.send("mine-1", "再跑一次测试", signal)
            assertEquals(listOf("agent", "send", "--id", "orca_session_id:mine-1", "--text", "再跑一次测试"),
                fixture.calls("agent send").single().dropLast(1))
            orca.stop("mine-1", signal)
            assertTrue("--now" in fixture.calls("agent send").last())
            assertThrows(OrcaError::class.java) { orca.send("term-1", "你好", signal) }
            assertThrows(IllegalArgumentException::class.java) { orca.read("pane:pane-7", 20, signal) }
        }
    }

    @Test fun handsASessionToAnotherAssistantInTheSameWorkspace() {
        fixture().use { fixture ->
            val id = sessions(fixture).handOff("mine-1", "codex", signal)
            val launch = fixture.calls("agent launch").single()
            assertEquals("codex", launch[launch.indexOf("--agent") + 1])
            assertEquals("chat", launch[launch.indexOf("--surface") + 1])
            assertEquals("id:repo-1::" + fixture.workspace.path, launch[launch.indexOf("--worktree") + 1])
            val prompt = launch[launch.indexOf("--prompt") + 1]
            assertTrue(prompt.startsWith("This work was handed to you from a dsh session"))
            assertTrue(prompt.contains("把 wordcount 修好"))
            assertTrue(prompt.contains("[Earlier reply]\n改了 wordcount.py 第 2 行。"))
            assertTrue(fixture.state().getJSONObject("sessions").has(id))
            // A chosen model goes with the launch.
            sessions(fixture).handOff("mine-1", "dsh:${OrcaFixture.PRO}", signal)
            val second = fixture.calls("agent launch").last()
            assertEquals(OrcaFixture.PRO, second[second.indexOf("--model") + 1])
        }
    }

    @Test fun theDirectoryNamesSessionsByProgramAndRoutesOperations() {
        fixture().use { fixture ->
            val directory = AgentSessionDirectory.of(listOf(fixture.plugin()))
            val listed = directory.list(signal)
            assertEquals("[\"codex\",\"claude\",\"dsh\"]", listed.getJSONObject("agents").getJSONArray("orca").toString())
            val rows = listed.getJSONArray("sessions")
            val ids = (0 until rows.length()).map { rows.getJSONObject(it).getString("id") }
            assertEquals(listOf("orca/mine-1", "orca/term-1", "orca/pane:pane-7"), ids)
            val read = directory.perform(JSONObject().put("action", "read").put("id", "orca/mine-1"), signal)
            assertEquals(3, read.getJSONArray("entries").length())
            val handed = directory.perform(JSONObject().put("action", "hand_off").put("id", "orca/mine-1").put("agent", "codex"), signal)
            assertTrue(handed.getString("session").startsWith("orca/sess-"))
            assertThrows(IllegalArgumentException::class.java) { directory.perform(JSONObject().put("action", "read").put("id", "other/x"), signal) }
            val binding = ModelBinding("orca", "codex", "cli")
            assertEquals("orca/sess-9", directory.sessionOf(ModelContinuation(binding, "sess-9")))
            assertNull(directory.sessionOf(ModelContinuation(ModelBinding("codex", "gpt", "x"), "sess-9")))
        }
    }

    @Test fun anOrcaWithoutRunningAppIsReportedNotThrown() {
        OrcaFixture.create(JSONObject().put("running", false)).use { fixture ->
            val listed = AgentSessionDirectory.of(listOf(fixture.plugin())).list(signal)
            assertEquals(0, listed.getJSONArray("sessions").length())
            assertEquals("orca", listed.getJSONArray("unavailable").getJSONObject(0).getString("program"))
        }
    }

    private val system = ChatMessage(Role.SYSTEM, "worker instructions")
    private val ticket = ChatMessage(Role.USER, "修好失败的测试")
    private fun stream(session: ModelSession, messages: List<ChatMessage>): String {
        val out = StringBuilder()
        session.stream(ModelInput(messages, emptyList())) { if (it is ChatStreamEvent.Content) out.append(it.text) }
        return out.toString()
    }

    @Test fun aTicketKeepsOnlyTheSessionIdAndGoesOnInTheSameChatAfterARestart() {
        OrcaFixture.create(JSONObject().put("turns", JSONArray().put(OrcaFixture.turn("第一轮完成。")).put(OrcaFixture.turn("第二轮完成。")))).use { fixture ->
            val first = fixture.plugin().open("codex", OrcaPlugin.CAPABILITIES, fixture.workspace)
            assertEquals("第一轮完成。", stream(first, listOf(system, ticket)))
            val saved = requireNotNull(first.exportContinuation())
            assertEquals("sess-1", saved.payload)
            first.close()
            // A new Reduction process opens a new session object and hands it the saved continuation.
            val again = fixture.plugin().open("codex", OrcaPlugin.CAPABILITIES, fixture.workspace)
            again.importContinuation(saved)
            val follow = ChatMessage(Role.USER, "再加一个测试")
            assertEquals("第二轮完成。", stream(again, listOf(system, ticket, ChatMessage(Role.ASSISTANT, "第一轮完成。"), follow)))
            assertEquals(1, fixture.calls("agent launch").size)
            val sent = fixture.calls("agent send").single()
            assertEquals("orca_session_id:sess-1", sent[sent.indexOf("--id") + 1])
            assertTrue(sent[sent.indexOf("--text") + 1].endsWith("再加一个测试"))
            assertFalse(sent[sent.indexOf("--text") + 1].contains("修好失败的测试"))
        }
    }

    @Test fun aChatClosedInOrcaSinceTheRestartIsReplacedWithAHandover() {
        OrcaFixture.create().use { fixture ->
            val session = fixture.plugin().open("codex", OrcaPlugin.CAPABILITIES, fixture.workspace)
            session.importContinuation(ModelContinuation(session.binding, "gone-1"))
            stream(session, listOf(system, ticket, ChatMessage(Role.ASSISTANT, "之前做了一半。"), ChatMessage(Role.USER, "继续")))
            val prompt = fixture.calls("agent launch").single().let { it[it.indexOf("--prompt") + 1] }
            assertTrue(prompt.contains("[Earlier reply]\n之前做了一半。"))
        }
    }
}
