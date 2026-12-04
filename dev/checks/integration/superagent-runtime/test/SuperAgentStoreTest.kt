package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.EffectKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class SuperAgentStoreTest {
    @get:Rule val directory = TemporaryFolder()
    private fun database() = File(directory.root, "superagent.sqlite3")
    @Test fun jsonEscapesPreserveUtf16ThroughActualSqliteRowsPatchesAndSessionReopening() {
        val sample="A🚀B\uD800end\uDC00"
        val file=database()
        val message=OutboundMessage("utf16",ChannelRef("test","main",mapOf("id" to "source")),sample,"reply")
        EffectFixture(file).use { h->
            h.store.triggers.save(Trigger("utf16","test",listOf(ThreadRef("test","main")),ActorRef("test","person"),true,
                "2026-12-01T00:00:00.000Z",sample,emptyMap()))
            h.store.set("utf16-scalar",sample)
            h.store.set("utf16-key",JSONObject().put(sample,"retained"))
            h.effects.enqueue(EffectKind.relay,"utf16",JSONObject().put("text",sample))
            h.store.receipts.add(message);h.store.receipts.settle(message,"sent")
        }
        Store(JdbcSqliteDatabase(file)).use { reopened->
            assertEquals(sample,reopened.triggers.get("utf16")!!.text)
            assertEquals(sample,reopened.get("utf16-scalar"))
            assertEquals("retained",(reopened.get("utf16-key") as JSONObject).getString(sample))
            assertEquals(sample,reopened.receipts.get(message.id)!!.message.text)
            assertEquals("sent",reopened.receipts.get(message.id)!!.status)
            val queued=reopened.sql{it.query("SELECT value FROM effect WHERE key=?","utf16").single().text(0)}
            assertTrue(queued.contains("\\ud800"));assertEquals(sample,JSONObject(queued).getString("text"))
        }
        val sessionFile=File(directory.root,"sessions.sqlite")
        SessionInbox(JdbcSqliteDatabase(sessionFile)).use { inbox->
            inbox.ensure(SessionInfo("worker-one",directory.root.path,"Work",SessionRole.worker))
            inbox.append("worker-one",SessionMessage("message",JSONObject().put("role","user").put("content",sample),
                JSONObject().put("kind","dsh-superagent")),SessionBox.nextStep)
            inbox.saveState("worker-one","opaque",JSONObject().put("payload",sample).toString())
        }
        SessionInbox(JdbcSqliteDatabase(sessionFile)).use { inbox->
            assertEquals(sample,inbox.messages("worker-one",SessionBox.nextStep).single().message().getString("content"))
            assertEquals(sample,JSONObject(inbox.state("worker-one","opaque")!!).getString("payload"))
        }
    }

    @Test fun afterCommitSeesActualNativeCommitAndCallbackFailureDoesNotUndoIt() {
        val file = database()
        val reported = mutableListOf<Throwable>()
        Store(JdbcSqliteDatabase(file, report = { reported.add(it) })).use { store ->
            var observed: Any? = null
            store.atomic {
                store.set("saved", 7)
                store.afterCommit {
                    Store(JdbcSqliteDatabase(file)).use { reopened -> observed = reopened.get("saved") }
                    error("callback failed after commit")
                }
                assertNull(observed)
            }
            assertEquals(7, observed)
            assertEquals("callback failed after commit", reported.single().message)
            assertEquals(7, store.get("saved"))
        }
    }
    @Test fun nestedRollbackDiscardsOnlyItsWritesAndCallbacks() {
        Store(JdbcSqliteDatabase(database())).use { store ->
            val observed = mutableListOf<String>()
            store.atomic {
                store.set("outer", "kept")
                store.afterCommit { observed.add("outer") }
                try {
                    store.atomic {
                        store.set("inner", "discard")
                        store.afterCommit { observed.add("inner") }
                        error("inner failed")
                    }
                } catch (failure: IllegalStateException) { assertEquals("inner failed", failure.message) }
                assertNull(store.get("inner"))
                assertTrue(observed.isEmpty())
                store.atomic { store.set("next", 8); store.afterCommit { observed.add("next") } }
            }
            assertEquals(listOf("outer", "next"), observed)
            assertEquals("kept", store.get("outer"))
            assertEquals(8, store.get("next"))
        }
    }
    @Test fun outerRollbackDiscardsSuccessfulNestedWorkAndAllCallbacks() {
        val file = database()
        Store(JdbcSqliteDatabase(file)).use { store ->
            var called = false
            try {
                store.atomic {
                    store.set("outer", 1)
                    store.atomic { store.set("inner", 2); store.afterCommit { called = true } }
                    error("outer failed")
                }
            } catch (failure: IllegalStateException) { assertEquals("outer failed", failure.message) }
            assertFalse(called)
        }
        Store(JdbcSqliteDatabase(file)).use { store ->
            assertNull(store.get("outer")); assertNull(store.get("inner"))
        }
    }
    @Test fun receiptIdentitySurvivesReopenWithdrawAndLateSettlement() {
        val file = database()
        val message = OutboundMessage("r1", ChannelRef("assistant", "conversation", mapOf("message" to "m1")), "First", "reply", "ticket")
        Store(JdbcSqliteDatabase(file)).use { store ->
            assertTrue(store.receipts.add(message))
            assertFalse(store.receipts.add(message.copy(text = "Must not replace")))
            assertEquals("First", store.receipts.get("r1")!!.message.text)
            assertTrue(store.receipts.withdraw("r1"))
            // The in-flight sender can still succeed after withdrawal; its permanent receipt returns.
            store.receipts.settle(message, "sent")
            assertFalse(store.receipts.withdraw("r1"))
        }
        Store(JdbcSqliteDatabase(file)).use { store ->
            assertEquals("sent", store.receipts.get("r1")!!.status)
            assertFalse(store.receipts.add(message))
            assertTrue(store.receipts.waiting().isEmpty())
        }
    }
    @Test fun perConversationOrderingStopsHoldingAfterTheFailureThreshold() {
        Store(JdbcSqliteDatabase(database())).use { store ->
            fun message(id: String, thread: String) = OutboundMessage(id, ChannelRef("assistant", thread, mapOf("message" to id)), id, "reply", "t")
            store.receipts.add(message("a", "same"))
            store.receipts.add(message("b", "same"))
            store.receipts.add(message("c", "different"))
            assertTrue(store.receipts.behind("b", 3))
            assertFalse(store.receipts.behind("c", 3))
            store.sql { db -> db.execute(
                "INSERT INTO effect(kind,key,value,seq,attempts,due,since) VALUES('reply','a','{}',1,3,0,'now')") }
            assertFalse(store.receipts.behind("b", 3))
        }
    }
    @Test fun foreignOrNewerDatabaseIsRejectedWithoutChangingItsBytes() {
        val foreign = File(directory.root, "personal.sqlite3")
        JdbcLedger(foreign).transaction { db ->
            db.execute("CREATE TABLE personal_card(id TEXT PRIMARY KEY, body TEXT NOT NULL)")
            db.execute("INSERT INTO personal_card VALUES('card','Preserve this')")
        }
        val before = digest(foreign)
        try { Store(JdbcSqliteDatabase(foreign)); fail("Foreign database must be refused") }
        catch (_: IllegalArgumentException) {}
        assertArrayEquals(before, digest(foreign))
        val newer = database()
        Store(JdbcSqliteDatabase(newer)).use { it.set("schema", 12) }
        val newerBefore = digest(newer)
        try { Store(JdbcSqliteDatabase(newer)); fail("Newer schema must be refused") }
        catch (_: IllegalArgumentException) {}
        assertArrayEquals(newerBefore, digest(newer))
    }
    @Test fun literalKvPrefixDoesNotExpandSqlWildcards() {
        Store(JdbcSqliteDatabase(database())).use { store ->
            store.set("test%_:one", 1); store.set("testXY:two", 2)
            assertEquals(listOf("test%_:one"), store.keys("test%_:"))
        }
    }
    private fun digest(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
}
