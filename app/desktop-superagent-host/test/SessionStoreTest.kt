package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.shared.QuestionStore
import com.mindtravel.reduction.plugin.harness.shared.SessionSchema
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class SessionStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private fun file(name: String = "session-log.sqlite3") = File(folder.root, name)

    @Test fun emptyStoreCreatesTheCurrentSchemaAndRejectsNewerVersions() {
        val target = file()
        SessionStore.ensure(target).use { database ->
            assertEquals(1L, database.withSession { it.query("SELECT version FROM session_store_schema WHERE id=1").single().long(0) })
            assertEquals(0, SessionLog(database).all().size)
        }
        assertTrue(target.isFile)

        val newer = file("newer.sqlite3")
        JdbcSqliteDatabase(newer).use { database ->
            database.transaction {
                it.execute("CREATE TABLE session_store_schema(id INTEGER PRIMARY KEY, version INTEGER NOT NULL)")
                it.execute("INSERT INTO session_store_schema VALUES(1, 2)")
            }
        }
        val failure = assertThrows(SessionSchema.UnsupportedVersion::class.java) { SessionStore.ensure(newer) }
        assertTrue(failure.message.orEmpty().contains("newer"))
    }

    @Test fun partialStoreIsCompletedWithoutLosingExistingVersion() {
        val target = file("partial.sqlite3")
        JdbcSqliteDatabase(target).use { database ->
            database.transaction {
                it.execute("CREATE TABLE session_store_schema(id INTEGER PRIMARY KEY, version INTEGER NOT NULL)")
                it.execute("INSERT INTO session_store_schema VALUES(1, 1)")
            }
        }
        SessionStore.ensure(target).use { database ->
            database.transaction { SessionSchema.installCore(it) }
            SessionLog(database).append("session", "message", JSONObject().put("text", "hello"), "test")
            assertEquals(1, SessionLog(database).all().size)
        }
    }

    @Test fun appendIsMonotonicReadableBySessionAndAppendOnly() {
        SessionStore.ensure(file()).use { database ->
            val log = SessionLog(database)
            val first = log.append("a", "message", JSONObject().put("text", "one"), "test", 10)
            val second = log.append("b", "message", JSONObject().put("text", "two"), "test", 20)
            val third = log.append("a", "receipt", JSONObject().put("text", "three"), "test", 30)
            assertTrue(first < second && second < third)
            assertEquals(listOf(first, third), log.read("a").map(SessionRecord::sequence))
            assertEquals(listOf(second), log.read("b").map(SessionRecord::sequence))
            assertEquals("one", log.read("a").first().payload().getString("text"))

            assertThrows(Exception::class.java) { database.transaction { it.execute("UPDATE session_event SET content='x'") } }
            assertThrows(Exception::class.java) { database.transaction { it.execute("DELETE FROM session_event") } }
            assertEquals(3, log.all().size)
        }
    }

    @Test fun concurrentAppendsGetDistinctIncreasingSequenceNumbers() {
        val target = file("concurrent.sqlite3")
        SessionStore.install(target)
        JdbcSqliteDatabase(target).use { database ->
            val log = SessionLog(database)
            val threads = 8
            val each = 40
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val work = (0 until threads).map { worker ->
                    pool.submit {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(each) { index ->
                            log.append("session-$worker", "message", JSONObject().put("index", index), "test")
                        }
                    }
                }
                start.countDown()
                work.forEach { it.get(60, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
            val records = log.all()
            assertEquals(threads * each, records.size)
            assertEquals(records.size, records.map(SessionRecord::sequence).distinct().size)
            assertEquals(records.map(SessionRecord::sequence).sorted(), records.map(SessionRecord::sequence))
            for (worker in 0 until threads) assertEquals(each, log.read("session-$worker").size)
        }
    }

    @Test fun aCorruptRecordIsReportedWithItsSequenceAndNeverSkipped() {
        SessionStore.ensure(file()).use { database ->
            val log = SessionLog(database)
            log.append("session", "message", JSONObject().put("text", "good"), "test")
            val sequence = database.transaction { sql ->
                sql.execute("INSERT INTO session_event(session_id, kind, content, at, source) VALUES('session','message','{',1,'test')")
                sql.query("SELECT last_insert_rowid()").single().long(0)
            }
            val corrupt = log.all().last()
            assertEquals(sequence, corrupt.sequence)
            val failure = assertThrows(IllegalStateException::class.java) { corrupt.payload() }
            assertTrue(failure.message.orEmpty().contains("sequence $sequence"))
        }
    }

    @Test fun deliveryAndQuestionsShareOneFileAndOneAppendOnlyLog() {
        val target = file()
        SessionStore.install(target)
        JdbcSqliteDatabase(target).use { database ->
            database.transaction { sql ->
                sql.execute("INSERT INTO conversation_route(id, value) VALUES('route-1', ?)",
                    JSONObject().put("libraryId", "library").put("conversationId", "conversation")
                        .put("originMessageId", "origin").put("originAt", 10)
                        .put("targetSource", "desktop").put("turn", "turn").put("thread", "thread").toString())
                sql.execute("INSERT INTO conversation_message(id, core_id, route, value) VALUES('delivery-1','core-1','route-1','{}')")
            }
            val questions = QuestionStore(JdbcLedger(target), sessionLog = true)
            questions.save("question-1", "project", "scope", "Continue?", JSONArray(), "super", "")
            val log = SessionLog(database)
            val sources = log.all().map(SessionRecord::source).toSet()
            assertEquals(setOf("conversation-delivery", "assistant-questions"), sources)
            assertTrue(log.all().any { it.kind == "conversation.route.insert" })
            assertTrue(log.all().any { it.kind == "question.super_question.insert" })
        }
        assertEquals(setOf("session-log.sqlite3"), Files.list(folder.root.toPath()).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".sqlite3") }.map { it.fileName.toString() }.toList().toSet()
        })
    }


    @Test fun severalWorkspaceScopesCanShareTheDeliveryTablesAndQuestionRows() {
        val target = file()
        SessionStore.install(target)
        QuestionStore(JdbcLedger(target), sessionLog = true)
            .save("question-1", "project", "scope", "Continue?", JSONArray(), "super", "")
        val host = object : ConversationDeliveryHost {
            override val lifetime = CancelSignal()
            override fun <T> authorized(scope: ConversationDeliveryScope, access: ConversationDeliveryAccess, action: () -> T): T = action()
            override fun channelAllowed(scope: ConversationDeliveryScope, route: ConversationDeliveryRoute) = false
            override fun <T : Any> withCurrentOutbound(message: OutboundMessage, action: () -> T): T? = null
            override fun counterpart(scope: ConversationDeliveryScope, recipient: String): String? = null
            override fun desktop(scope: ConversationDeliveryScope): ConversationDeliveryReceiver? = null
            override fun confirmed(message: OutboundMessage, result: SendResult) = CompletableFuture.completedFuture(Unit)
            override fun wake(scope: ConversationDeliveryScope) = Unit
            override fun observe(scope: ConversationDeliveryScope, type: String, value: JSONObject) = Unit
        }
        val first = SuperAgentConversationDelivery(
            ConversationDeliveryScope("workspace-1", "binding-1", "library-1"), JdbcSqliteDatabase(target), host)
        val second = SuperAgentConversationDelivery(
            ConversationDeliveryScope("workspace-2", "binding-2", "library-1"), JdbcSqliteDatabase(target), host)
        try {
            JdbcSqliteDatabase(target).use { database ->
                database.withSession { sql ->
                    assertEquals(2, sql.query("SELECT * FROM conversation_delivery_schema").size)
                    assertEquals(1, sql.query("SELECT * FROM super_question").size)
                }
            }
        } finally {
            first.close()
            second.close()
        }
    }

    @Test fun projectionsRebuildFromTheLogAlone() {
        val target = file()
        SessionStore.install(target)
        JdbcSqliteDatabase(target).use { database ->
            database.transaction { sql ->
                sql.execute("INSERT INTO conversation_route(id, value) VALUES('route-1', '{}')")
                sql.execute("INSERT INTO conversation_message(id, core_id, route, value) VALUES('delivery-1','core-1','route-1','{}')")
                sql.execute("INSERT INTO conversation_offer VALUES('delivery-1','desktop',10)")
                sql.execute("INSERT INTO conversation_receipt(message, recipient, displayed) VALUES('delivery-1','desktop','shown')")
                sql.execute("INSERT INTO conversation_clear VALUES('desktop', 10)")
                sql.execute("INSERT INTO conversation_confirmation(message, outcome, applied) VALUES('delivery-1','sent',1)")
            }
            val questions = QuestionStore(JdbcLedger(target), sessionLog = true)
            questions.save("question-1", "project", "scope", "Continue?", JSONArray(), "super", "")
            val before = snapshot(database)
            val replayed = SessionProjection.rebuild(database)
            assertTrue(replayed > 0)
            assertEquals(before, snapshot(database))
            // The log is still append-only after the rebuild reinstalls its triggers.
            assertThrows(Exception::class.java) { database.transaction { it.execute("DELETE FROM session_event") } }
        }
    }

    @Test fun taskCountsRebuildFromCommittedTicketSnapshotsOnly() {
        val tickets = listOf(
            """{"assignments":[{"state":"pending"}]}""",
            """{"assignments":[{"report":{"state":"failed"}},{"state":"running"}]}""",
            """{"ended":{"outcome":"completed"},"assignments":[{"report":{"state":"failed"}}]}""",
            """{"attention":{"question":"Which file?"},"assignments":[{"report":{"state":"blocked"}}]}""",
            """{"ended":{"outcome":"dropped"},"attention":{"question":"stale"}}""",
        )
        val engineFolder = folder.newFolder("engine")
        val engine = File(engineFolder, "orchestrator.sqlite")
        DriverManager.getConnection("jdbc:sqlite:" + engine.absolutePath).use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TABLE ticket(value TEXT NOT NULL, " +
                    "open INTEGER AS (CASE WHEN json_extract(value, '$.ended') IS NULL THEN 1 END))")
                connection.prepareStatement("INSERT INTO ticket(value) VALUES(?)").use { insert ->
                    for (value in tickets) { insert.setString(1, value); insert.executeUpdate() }
                }
            }
        }
        val expected = workspaceTaskCounts(engine)

        val target = file()
        SessionStore.ensure(target).use { database ->
            val log = SessionLog(database)
            for (value in tickets) log.append("workspace", "task.snapshot", JSONObject(value), "test")
            val rebuilt = SessionProjection.taskCounts(log.all())
            for (key in listOf("succeeded", "inProgress", "waiting", "interrupted"))
                assertEquals(expected.getInt(key), rebuilt.getInt(key))
        }
        assertFalse(engine.parentFile.listFiles().orEmpty().any { it.name == SessionStore.FILE_NAME })
    }

    private fun snapshot(database: JdbcSqliteDatabase): Map<String, List<List<String>>> {
        val tables = listOf("conversation_route", "conversation_message", "conversation_offer",
            "conversation_receipt", "conversation_clear", "conversation_confirmation",
            "super_question", "user_answer", "answer_delivery", "question_archive")
        return database.withSession { sql ->
            tables.associateWith { table ->
                sql.query("SELECT * FROM $table ORDER BY rowid").map { row ->
                    (0 until row.size).map { index -> if (row.isNull(index)) "NULL" else row.value(index).toString() }
                }
            }
        }
    }
}
