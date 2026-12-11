package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.shared.QuestionStore
import com.mindtravel.reduction.plugin.harness.shared.SessionSchema
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LegacySessionMigrationTest {
    @get:Rule val folder = TemporaryFolder()

    private fun data() = folder.newFolder("data").also { File(it, "native-runtime").mkdirs() }

    private fun legacyQuestions(data: File): File =
        File(File(data, "native-runtime"), "assistant-questions.sqlite3")

    private fun legacyDelivery(data: File, name: String = "workspace-1"): File =
        File(File(File(data, "native-runtime/superagent-workspaces"), name), "conversation-delivery.sqlite3")

    private fun questionFixture(file: File) {
        val store = QuestionStore(JdbcLedger(file))
        store.save("question-1", "project", "scope", "Continue?", JSONArray(), "super", "")
        store.decide("question-1", QuestionStore.AnswerBinding("project", "scope", "device-a"), false, "go on", null)
    }

    private fun deliveryFixture(file: File, version: Long = 1) {
        file.parentFile.mkdirs()
        JdbcSqliteDatabase(file).use { database ->
            database.transaction { sql ->
                SessionSchema.installConversationTables(sql)
                sql.execute("INSERT INTO conversation_delivery_schema(version, scope) VALUES(?,?)", version,
                    JSONObject().put("workspaceId", "workspace").put("bindingId", "binding").put("libraryId", "library").toString())
                sql.execute("INSERT INTO conversation_route(id, value) VALUES('route-1', ?)",
                    JSONObject().put("libraryId", "library").put("conversationId", "conversation")
                        .put("originMessageId", "origin").put("originAt", 10)
                        .put("targetSource", "desktop").put("turn", "turn").put("thread", "thread").toString())
                sql.execute("INSERT INTO conversation_message(id, core_id, route, value) VALUES('delivery-1','core-1','route-1','{}')")
                sql.execute("INSERT INTO conversation_offer VALUES('delivery-1','desktop',10)")
                sql.execute("INSERT INTO conversation_receipt(message, recipient, displayed) VALUES('delivery-1','desktop','shown')")
                sql.execute("INSERT INTO conversation_clear VALUES('desktop', 10)")
                sql.execute("INSERT INTO conversation_confirmation(message, outcome, applied) VALUES('delivery-1','sent',1)")
            }
        }
    }

    @Test fun copiesBothLegacyDatabasesOnceAndLeavesTheOriginals() {
        val data = data()
        val questions = legacyQuestions(data).also(::questionFixture)
        val delivery = legacyDelivery(data).also(::deliveryFixture)
        val questionBytes = questions.readBytes()
        val deliveryBytes = delivery.readBytes()

        assertEquals(2, LegacySessionMigration.migrate(data))

        SessionStore.ensure(SessionStore.file(data)).use { database ->
            database.withSession { sql ->
                assertEquals(1, sql.query("SELECT * FROM super_question").size)
                assertEquals(1, sql.query("SELECT * FROM user_answer").size)
                assertEquals(1, sql.query("SELECT * FROM answer_delivery").size)
                assertEquals(1, sql.query("SELECT * FROM conversation_route").size)
                assertEquals(1, sql.query("SELECT * FROM conversation_message").size)
                assertEquals(1, sql.query("SELECT * FROM conversation_offer").size)
                assertEquals(1, sql.query("SELECT * FROM conversation_receipt").size)
                assertEquals(1, sql.query("SELECT * FROM conversation_clear").size)
                assertEquals(1, sql.query("SELECT * FROM conversation_confirmation").size)
                assertEquals(2, sql.query("SELECT * FROM legacy_session_migration").size)
            }
            assertTrue(SessionLog(database).all().isNotEmpty())
        }

        assertTrue(questions.isFile)
        assertTrue(delivery.isFile)
        assertTrue(questionBytes.contentEquals(questions.readBytes()))
        assertTrue(deliveryBytes.contentEquals(delivery.readBytes()))
        assertTrue(File(questions.parentFile, questions.name + ".pre-session-log.bak").isFile)
        assertTrue(File(delivery.parentFile, delivery.name + ".pre-session-log.bak").isFile)

        assertEquals(0, LegacySessionMigration.migrate(data))
        SessionStore.ensure(SessionStore.file(data)).use { database ->
            database.withSession { sql ->
                assertEquals(1, sql.query("SELECT * FROM conversation_route").size)
                assertEquals(1, sql.query("SELECT * FROM super_question").size)
                assertEquals(2, sql.query("SELECT * FROM legacy_session_migration").size)
            }
        }
    }

    @Test fun anUnreadableLegacyFileIsLeftUntouchedAndDoesNotBlockTheRest() {
        val data = data()
        val questions = legacyQuestions(data).apply { writeText("not a database") }
        val delivery = legacyDelivery(data).also(::deliveryFixture)
        val bytes = questions.readBytes()

        assertEquals(1, LegacySessionMigration.migrate(data))

        assertTrue(bytes.contentEquals(questions.readBytes()))
        SessionStore.ensure(SessionStore.file(data)).use { database ->
            database.withSession { it.query("SELECT * FROM conversation_message").size.also { size -> assertEquals(1, size) } }
        }
    }

    @Test fun aNewerLegacySchemaRefusesToMigrateAndKeepsItsFile() {
        val data = data()
        val delivery = legacyDelivery(data).also { deliveryFixture(it, version = 2) }
        val bytes = delivery.readBytes()

        val failure = assertThrows(SessionSchema.UnsupportedVersion::class.java) { LegacySessionMigration.migrate(data) }

        assertTrue(failure.message.orEmpty().contains("newer"))
        assertTrue(bytes.contentEquals(delivery.readBytes()))
    }
}
