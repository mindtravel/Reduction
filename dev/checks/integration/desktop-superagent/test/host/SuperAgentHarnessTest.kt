package com.mindtravel.reduction.checks.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.host.SuperAgentWorkspaceHost
import com.mindtravel.reduction.app.desktopsuperagent.host.SuperAgentHarness

import com.mindtravel.reduction.runtime.api.workflow.TaskHarness
import com.mindtravel.reduction.data.storage.JdbcLedger
import java.io.File
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SuperAgentHarnessTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun questionSurvivesHostRecreationAndDeliveredAnswerIsIdempotent() {
        val database = File(directory.root, "questions.sqlite3")
        var closes = 0
        var deliveries = 0
        fun open(): TaskHarness {
            val host = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SuperAgentWorkspaceHost::class.java)) { _, method, _ ->
                when (method.name) {
                    "scope" -> "scope-a"
                    "attentionQuestions" -> emptyList<JSONObject>()
                    "close" -> { closes++; null }
                    else -> error("Unexpected workspace operation: "+method.name)
                }
            } as SuperAgentWorkspaceHost
            return SuperAgentHarness(database, { listOf("a") }, { null }, { _, _, _, _ -> deliveries++; true }) { host }
        }
        val version = open().use { it.ask("a", "turn-1", "继续吗？", emptyList()).getString("version") }
        open().use { harness ->
            // TQ03: naming a workspace does not tie the question to a piece of work.
            assertEquals(0, harness.questions().length())
            val answer = JSONObject().put("project", "a").put("order", version).put("version", version).put("decision", "input").put("note", "继续")
            assertTrue(harness.answer(answer, "").getBoolean("ok"))
            assertTrue(harness.answer(answer, "").getBoolean("ok"))
            assertEquals(0, harness.questions().length())
        }
        assertEquals(2, closes)
        assertEquals(1, deliveries)
    }

    @Test fun conversationQuestionTiedToNoWorkStaysOutOfTheInboxButRemainsAnswerable() {
        val database = File(directory.root, "conversation-question.sqlite3")
        var deliveries = 0
        fun open(): TaskHarness {
            val host = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SuperAgentWorkspaceHost::class.java)) { _, method, _ ->
                when (method.name) {
                    "attentionQuestions" -> emptyList<JSONObject>()
                    "close" -> null
                    else -> error("Unexpected workspace operation: " + method.name)
                }
            } as SuperAgentWorkspaceHost
            return SuperAgentHarness(database, { emptyList() }, { null }, { _, _, _, _ -> deliveries++; true }) { host }
        }
        val version = open().use { it.ask("", "turn-chat", "顺便问一下，要保留原格式吗？", emptyList()).getString("version") }
        open().use { harness ->
            assertEquals(0, harness.questions().length())
            // TQ01 still holds: a question a piece of work is waiting on is listed.
            assertTrue(JdbcLedger(database).transaction { sql ->
                sql.rows("SELECT project, root FROM super_question WHERE id=?", version).single() == listOf("", "")
            })
            val answer = JSONObject().put("project", "").put("order", version).put("version", version).put("decision", "input").put("note", "保留")
            assertTrue(harness.answer(answer, "").getBoolean("ok"))
        }
        assertEquals(1, deliveries)
    }

    @Test fun reopensQueuedClarificationAndChecksIdentityBeforeDelivery() {
        val database = File(directory.root, "assistant-questions.sqlite3")
        var scope = "scope-a"
        var phone = "device-a"
        var accept = false
        val attempts = mutableListOf<Pair<String, String>>()
        fun open(): TaskHarness {
            val host = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SuperAgentWorkspaceHost::class.java)) { _, method, _ ->
                when (method.name) {
                    "scope" -> scope
                    "attentionQuestions" -> emptyList<JSONObject>()
                    "close" -> null
                    else -> error("Unexpected workspace operation: " + method.name)
                }
            } as SuperAgentWorkspaceHost
            return SuperAgentHarness(database, { listOf("a") }, { phone }, { _, _, id, session ->
                attempts += id to session
                accept
            }) { host }
        }
        fun reply(version: String, decision: String = "input") = JSONObject()
            .put("project", "a").put("order", version).put("version", version).put("decision", decision)
            .put("note", if (decision == "input") "继续" else "")
        val version = open().use { harness ->
            val version = harness.ask("a", "turn-1", "继续吗？", emptyList()).getString("version")
            scope = "scope-replaced"
            assertThrows(IllegalStateException::class.java) { harness.answer(reply(version), phone) }
            scope = "scope-a"
            assertEquals(0, harness.questions().length())
            assertTrue(harness.answer(reply(version), phone).getBoolean("ok"))
            assertEquals(1, attempts.size)
            assertEquals(0, harness.questions().length())
            version
        }
        val stored = JdbcLedger(database).transaction { sql ->
            sql.rows("SELECT version, project, scope, origin FROM answer_delivery WHERE pending<>''").single()
        }
        assertEquals(listOf(version, "a", "scope-a", "device-a"), stored)
        open().use { harness ->
            accept = true
            phone = "device-b"
            assertThrows(IllegalArgumentException::class.java) { harness.answer(reply(version), phone) }
            harness.deliverQueuedAnswers()
            assertEquals(1, attempts.size)
            phone = "device-a"
            harness.deliverQueuedAnswers()
            assertEquals(listOf(attempts.first(), attempts.first()), attempts)
            assertTrue(JdbcLedger(database).transaction { sql ->
                sql.rows("SELECT version FROM answer_delivery WHERE pending<>''").isEmpty()
            })
            assertTrue(harness.answer(reply(version), phone).getBoolean("ok"))
            val hide = harness.ask("a", "turn-2", "还需要吗？", emptyList()).getString("version")
            assertTrue(harness.answer(reply(hide, "archive"), phone).getBoolean("ok"))
            assertEquals(2, attempts.size)
        }
        open().use { assertEquals(0, it.questions().length()) }
        val tables = JdbcLedger(database).transaction {
            it.rows("SELECT name FROM sqlite_master WHERE type='table'").map(List<String>::single).toSet()
        }
        assertEquals(setOf("super_question", "user_answer", "answer_delivery", "question_archive"), tables)
    }
}
