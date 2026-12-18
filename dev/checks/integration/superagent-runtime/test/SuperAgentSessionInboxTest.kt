package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.runtime.api.storage.QueryTelemetry
import com.mindtravel.reduction.runtime.api.storage.writeMetric
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AgentDelivery
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class SuperAgentSessionInboxTest {
    @get:Rule val directory = TemporaryFolder()
    private val info = SessionInfo("worker-one", "/workspace/one", "First ticket", SessionRole.worker)
    private fun file() = File(directory.root, "sessions.sqlite")
    private fun rows(file: File, session: String = info.id): List<Pair<String,String>> = JdbcSqliteDatabase(file).use { db ->
        db.withSession { it.query("SELECT id,box FROM session_message WHERE session=? ORDER BY seq", session).map { it.text(0) to it.text(1) } }
    }
    private fun observation(file: File, id: String, event: String): JSONObject {
        val row = rows(file).firstOrNull { it.first == id }
        return JSONObject().put("event", event).put("state", when(row?.second) {
            null -> "Missing"; "history" -> "Read"; else -> "Queued"
        }).put("proof", JSONObject().put("messageId",id).put("persistedRows",JSONArray(rows(file).map {
            JSONObject().put("id",it.first).put("box",it.second)
        })))
    }
    private fun writeTrace(name: String, trace: List<JSONObject>) {
        System.getProperty("sessionContractEvidence")?.let {
            File(it).mkdirs()
            File(it, "$name.json").writeText(JSONObject().put("case",name).put("trace",JSONArray(trace)).toString(2))
        }
    }
    @Test fun acknowledgementsFollowCommitAndRetriesSurviveReopening() {
        val file = file()
        val trace = mutableListOf<JSONObject>()
        var id = ""
        SessionInbox(JdbcSqliteDatabase(file)).use { inbox ->
            val delivery = AgentDelivery(inbox) { _, _ -> }
            val target = delivery.ensure(info)
            id = delivery.promptedId("input-1")
            delivery.prompt(target,"input-1","original",DeliveryMode.Steer,accepted = {
                assertEquals(listOf(id to "nextStep"), rows(file))
            })
            trace += observation(file,id,"SD01")
            delivery.prompt(target,"input-1","changed retry must not overwrite",DeliveryMode.Queue)
            trace += observation(file,id,"SD04")
            assertEquals("original",inbox.messages(info.id,SessionBox.nextStep).single().message().getString("content"))
            assertEquals(listOf(id),inbox.beginStep(info.id,false).map { it.id })
            trace += observation(file,id,"SD05")
            delivery.prompt(target,"input-1","replayed after read",DeliveryMode.Steer)
            trace += observation(file,id,"SD06")
        }
        SessionInbox(JdbcSqliteDatabase(file)).use { reopened ->
            val delivery = AgentDelivery(reopened) { _, _ -> }
            val target = delivery.ensure(info)
            assertTrue(delivery.holds(target,"input-1"))
            assertTrue(reopened.beginStep(info.id,true).isEmpty())
            assertEquals("original",reopened.messages(info.id,SessionBox.history).single().message().getString("content"))
            trace += observation(file,id,"SD07")
        }
        writeTrace("queued-read-reopen",trace)
    }
    @Test fun noticeInjectsHistoryWithoutWakingAndKeepsHistoryAdoptionOrder() {
        val file=file(); val wakes=AtomicInteger()
        SessionInbox(JdbcSqliteDatabase(file)).use { inbox ->
            val delivery=AgentDelivery(inbox) { _,_->wakes.incrementAndGet() }
            val target=delivery.ensure(info)
            delivery.prompt(target,"queued","queued first",DeliveryMode.Queue)
            delivery.send(target,"notice:policy:hash","notice now",DeliveryMode.Inject("policy changed"))
            val noticeId="dsh-superagent:notice:policy:hash"
            writeTrace("notice",listOf(observation(file,noticeId,"SD02")))
            assertEquals(1,wakes.get())
            val notice=inbox.messages(info.id,SessionBox.history).single()
            assertEquals("dsh-superagent",notice.source().getString("kind"))
            assertEquals("notice",notice.source().getString("form"))
            assertEquals("policy changed",notice.source().getString("summary"))
            inbox.beginStep(info.id,true)
            assertEquals(listOf(noticeId,delivery.promptedId("queued")),inbox.messages(info.id,SessionBox.history).map { it.id })
        }
    }
    @Test fun nextStepDoesNotConsumeNextTurnAndNewTurnPreservesArrivalOrder() {
        SessionInbox(JdbcSqliteDatabase(file())).use { inbox ->
            val d=AgentDelivery(inbox) { _, _ -> };val target=d.ensure(info)
            d.prompt(target,"a","a",DeliveryMode.Queue)
            d.prompt(target,"b","b",DeliveryMode.Steer)
            d.prompt(target,"c","c",DeliveryMode.Queue)
            assertEquals(listOf(d.promptedId("b")),inbox.beginStep(info.id,false).map { it.id })
            assertEquals(listOf(d.promptedId("a"),d.promptedId("c")),inbox.beginStep(info.id,true).map { it.id })
            assertEquals(listOf("b","a","c"),inbox.messages(info.id,SessionBox.history).map { it.message().getString("content") })
            assertTrue(inbox.beginStep(info.id,true).isEmpty())
        }
    }
    @Test fun concurrentDeliveryQueuesOneMessageAndWakesOnce() {
        SessionInbox(JdbcSqliteDatabase(file())).use { inbox ->
            val wakes=AtomicInteger();val accepts=AtomicInteger()
            val delivery=AgentDelivery(inbox) { _,_->wakes.incrementAndGet() }
            val target=delivery.ensure(info);val workers=Executors.newFixedThreadPool(8)
            try {
                val sends=(1..32).map { workers.submit { delivery.prompt(target,"same","text",DeliveryMode.Queue,accepted={accepts.incrementAndGet()}) } }
                sends.forEach { it.get(3,TimeUnit.SECONDS) }
                assertEquals(1,inbox.messages(info.id,SessionBox.nextTurn).size)
                assertEquals(1,wakes.get());assertEquals(32,accepts.get())
            } finally { workers.shutdownNow();assertTrue(workers.awaitTermination(3,TimeUnit.SECONDS)) }
        }
    }
    @Test fun disposedCancelledAndUnauthorizedTargetsDoNotWriteOrAcknowledge() {
        SessionInbox(JdbcSqliteDatabase(file())).use { inbox ->
            val d=AgentDelivery(inbox) { _, _ -> };val target=d.ensure(info);val accepts=AtomicInteger()
            d.dispose(target)
            val current=d.ensure(info);assertNotSame(target,current)
            assertThrows(IllegalStateException::class.java) { d.prompt(target,"old","old",DeliveryMode.Queue,accepted={accepts.incrementAndGet()}) }
            d.dispose(target) // late disposal must not remove the replacement
            assertSame(current,d.current(info.id))
            assertThrows(IllegalStateException::class.java) { d.prompt(current,"cancel","x",DeliveryMode.Queue,checkActive={error("cancelled")},accepted={accepts.incrementAndGet()}) }
            assertThrows(IllegalArgumentException::class.java) { d.prompt(current,"denied","x",DeliveryMode.Queue,authorize={throw IllegalArgumentException("revoked")},accepted={accepts.incrementAndGet()}) }
            assertTrue(rows(file()).isEmpty());assertEquals(0,accepts.get())
        }
    }
    @Test fun failedInsertionRollsBackAndRetryKeepsTheSameIdentity() {
        val file=file()
        SessionInbox(JdbcSqliteDatabase(file)).use { inbox ->
            val d=AgentDelivery(inbox) { _, _ -> };val target=d.ensure(info);val id=d.promptedId("input")
            JdbcSqliteDatabase(file).use { db->db.withSession { it.execute("CREATE TRIGGER reject_message BEFORE INSERT ON session_message BEGIN SELECT RAISE(FAIL,'disk fixture'); END") } }
            assertThrows(Exception::class.java) { d.prompt(target,"input","saved once",DeliveryMode.Queue) }
            val trace=mutableListOf(observation(file,id,"SD03"))
            JdbcSqliteDatabase(file).use { db->db.withSession { it.execute("DROP TRIGGER reject_message") } }
            d.prompt(target,"input","saved once",DeliveryMode.Queue)
            trace+=observation(file,id,"SD01")
            writeTrace("failed-save",trace)
        }
    }
    @Test fun failedAdoptionDoesNotPartiallyMoveTheStepIntoHistory() {
        val file=file()
        SessionInbox(JdbcSqliteDatabase(file)).use { inbox ->
            val d=AgentDelivery(inbox) { _, _ -> };val target=d.ensure(info)
            d.prompt(target,"a","a",DeliveryMode.Steer);d.prompt(target,"b","b",DeliveryMode.Steer)
            JdbcSqliteDatabase(file).use { db->db.withSession { it.execute(
                "CREATE TRIGGER reject_second BEFORE UPDATE ON session_message WHEN OLD.seq=2 BEGIN SELECT RAISE(FAIL,'interrupted'); END") } }
            assertThrows(Exception::class.java) { inbox.beginStep(info.id,false) }
            assertTrue(inbox.messages(info.id,SessionBox.history).isEmpty())
            assertEquals(2,inbox.messages(info.id,SessionBox.nextStep).size)
            JdbcSqliteDatabase(file).use { db->db.withSession { it.execute("DROP TRIGGER reject_second") } }
            assertEquals(2,inbox.beginStep(info.id,false).size)
        }
    }
    @Test fun existingSessionStoreGainsTheHistoryIndexWithoutChangingHistoryAndSkipsMaxForAnEmptyStep() {
        val file = file()
        JdbcSqliteDatabase(file).use { db -> db.transaction { sql ->
            sql.execute("CREATE TABLE superagent_session_schema (version INTEGER NOT NULL)")
            sql.execute("INSERT INTO superagent_session_schema VALUES(1)")
            sql.execute("CREATE TABLE agent_session (id TEXT PRIMARY KEY, directory TEXT NOT NULL, title TEXT NOT NULL, role TEXT NOT NULL)")
            sql.execute("CREATE TABLE session_message (seq INTEGER PRIMARY KEY AUTOINCREMENT, session TEXT NOT NULL, id TEXT NOT NULL, " +
                "delivery_id TEXT, box TEXT NOT NULL, history_order INTEGER, value TEXT NOT NULL, UNIQUE(session,delivery_id))")
            sql.execute("CREATE INDEX session_message_box ON session_message(session,box,seq)")
            sql.execute("CREATE INDEX session_message_delivery ON session_message(session,delivery_id)")
            sql.execute("CREATE TABLE session_event (session TEXT NOT NULL,event_key TEXT NOT NULL,message_seq INTEGER NOT NULL,PRIMARY KEY(session,event_key))")
            sql.execute("CREATE TABLE session_state (session TEXT NOT NULL,name TEXT NOT NULL,value TEXT NOT NULL,PRIMARY KEY(session,name))")
            sql.execute("INSERT INTO agent_session(id,directory,title,role) VALUES(?,?,?,?)", info.id, info.directory, info.title, info.role.name)
            fun value(id: String, text: String) = JSONObject().put("id", id)
                .put("message", JSONObject().put("role", "user").put("content", text))
                .put("source", JSONObject().put("kind", "dsh-superagent")).toString()
            sql.execute("INSERT INTO session_message(session,id,delivery_id,box,history_order,value) VALUES(?,?,?,?,?,?)",
                info.id, "late", null, "history", 5, value("late", "后写的"))
            sql.execute("INSERT INTO session_message(session,id,delivery_id,box,history_order,value) VALUES(?,?,?,?,?,?)",
                info.id, "early", null, "history", 2, value("early", "先写的"))
        } }
        val before = JdbcSqliteDatabase(file).use { db -> db.withSession { session ->
            session.query("SELECT seq,id,history_order,value FROM session_message WHERE session=? ORDER BY seq", info.id)
                .map { listOf(it.long(0).toString(), it.text(1), it.long(2).toString(), it.text(3)) }
        } }
        val telemetry = QueryTelemetry()
        SessionInbox(telemetry.wrap(JdbcSqliteDatabase(file))).use { inbox ->
            JdbcSqliteDatabase(file).use { db -> db.withSession { session ->
                val indexCount = session.query("SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='session_message_history'").single().long(0)
                val columns = session.query("PRAGMA index_info(session_message_history)").map { it.text(2) }
                val plan = session.query("EXPLAIN QUERY PLAN SELECT COALESCE(MAX(history_order),0)+1 FROM session_message WHERE session=?", info.id)
                    .map { it.text(3) }
                val metric = JSONObject().put("indexCount", indexCount).put("columns", JSONArray(columns)).put("plan", JSONArray(plan))
                writeMetric("item5-inbox-upgrade", metric)
            } }
            assertEquals(listOf("early", "late"), inbox.messages(info.id, SessionBox.history).map { it.id })
            assertEquals(listOf("先写的", "后写的"), inbox.messages(info.id, SessionBox.history).map { it.message().getString("content") })
            val after = JdbcSqliteDatabase(file).use { db -> db.withSession { session ->
                session.query("SELECT seq,id,history_order,value FROM session_message WHERE session=? ORDER BY seq", info.id)
                    .map { listOf(it.long(0).toString(), it.text(1), it.long(2).toString(), it.text(3)) }
            } }
            assertEquals("opening must not rewrite existing history rows", before, after)
            telemetry.reset()
            assertTrue(inbox.beginStep(info.id, false).isEmpty())
            val sql = telemetry.statements.map { it.sql }
            writeMetric("item5-inbox-empty-step", JSONObject().put("sql", JSONArray(sql)))
            val index = JdbcSqliteDatabase(file).use { db -> db.withSession { session ->
                session.query("SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='session_message_history'").single().long(0)
            } }
            val columns = JdbcSqliteDatabase(file).use { db -> db.withSession { session ->
                session.query("PRAGMA index_info(session_message_history)").map { it.text(2) }
            } }
            val plan = JdbcSqliteDatabase(file).use { db -> db.withSession { session ->
                session.query("EXPLAIN QUERY PLAN SELECT COALESCE(MAX(history_order),0)+1 FROM session_message WHERE session=?", info.id)
                    .map { it.text(3) }
            } }
            assertEquals("old store must receive the history index", 1L, index)
            assertEquals(listOf("session", "history_order"), columns)
            assertTrue(plan.toString(), plan.any { it.contains("session_message_history") })
            assertTrue(plan.toString(), plan.none { it.startsWith("SCAN ") })
            assertTrue("empty beginStep must not query MAX: $sql", sql.none { it.contains("MAX(history_order)") })
            assertTrue(inbox.append(info.id, SessionMessage("new", JSONObject().put("role", "user").put("content", "新增"),
                JSONObject().put("kind", "dsh-superagent")), SessionBox.history))
            assertEquals(listOf("early", "late", "new"), inbox.messages(info.id, SessionBox.history).map { it.id })
            inbox.append(info.id, SessionMessage("queued", JSONObject().put("role", "user").put("content", "排队"),
                JSONObject().put("kind", "dsh-superagent")), SessionBox.nextTurn)
            assertEquals(listOf("queued"), inbox.beginStep(info.id, true).map { it.id })
            assertEquals(listOf("early", "late", "new", "queued"), inbox.messages(info.id, SessionBox.history).map { it.id })
        }
    }

    @Test fun largeHistoryReadsAndWritesUseTheIndexPerSessionAndStayUnique() {
        val file = file()
        val telemetry = QueryTelemetry()
        SessionInbox(JdbcSqliteDatabase(file)).use { inbox -> inbox.ensure(info); inbox.ensure(info.copy(id = "worker-two", directory = "/workspace/two")) }
        JdbcSqliteDatabase(file).use { db -> db.transaction { sql ->
            for (i in 1..10_000) {
                val row = JSONObject().put("id", "seed-$i")
                    .put("message", JSONObject().put("role", "user").put("content", "历史 $i"))
                    .put("source", JSONObject().put("kind", "dsh-superagent")).toString()
                sql.execute("INSERT INTO session_message(session,id,delivery_id,box,history_order,value) VALUES(?,?,?,?,?,?)",
                    info.id, "seed-$i", null, "history", i.toLong(), row)
            }
            val other = JSONObject().put("id", "other-1")
                .put("message", JSONObject().put("role", "user").put("content", "另一会话"))
                .put("source", JSONObject().put("kind", "dsh-superagent")).toString()
            sql.execute("INSERT INTO session_message(session,id,delivery_id,box,history_order,value) VALUES(?,?,?,?,?,?)",
                "worker-two", "other-1", null, "history", 7L, other)
        } }
        SessionInbox(telemetry.wrap(JdbcSqliteDatabase(file))).use { inbox ->
            val plan = JdbcSqliteDatabase(file).use { db -> db.withSession { session ->
                session.query("EXPLAIN QUERY PLAN SELECT COALESCE(MAX(history_order),0)+1 FROM session_message WHERE session=?", info.id)
                    .map { it.text(3) }
            } }
            val planHasIndex = plan.any { it.contains("session_message_history") }
            telemetry.reset()
            val appendStart = System.nanoTime()
            assertTrue(inbox.append(info.id, SessionMessage("tail", JSONObject().put("role", "user").put("content", "尾部"),
                JSONObject().put("kind", "dsh-superagent")), SessionBox.history))
            val appendNs = System.nanoTime() - appendStart
            val appendStatements = telemetry.statements.map { it.sql }
            assertTrue(appendStatements.none { it.contains("SCAN session_message") })
            telemetry.reset()
            val queued = SessionMessage("next", JSONObject().put("role", "user").put("content", "下一步"),
                JSONObject().put("kind", "dsh-superagent"))
            inbox.append(info.id, queued, SessionBox.nextStep)
            telemetry.reset()
            val stepStart = System.nanoTime()
            val adopted = inbox.beginStep(info.id, false)
            val stepNs = System.nanoTime() - stepStart
            assertEquals(listOf("next"), adopted.map { it.id })
            val stepStatements = telemetry.statements.map { it.sql }
            val orders = JdbcSqliteDatabase(file).use { db -> db.withSession { session ->
                session.query("SELECT history_order FROM session_message WHERE session=? AND box='history' ORDER BY history_order", info.id)
                    .map { it.long(0) }
            } }
            assertEquals((1L..10_002L).toList(), orders)
            assertEquals(listOf("other-1"), inbox.messages("worker-two", SessionBox.history).map { it.id })
            val metric = JSONObject().put("rows", 10_000).put("appendNs", appendNs).put("stepNs", stepNs)
                .put("appendSql", JSONArray(appendStatements)).put("stepSql", JSONArray(stepStatements)).put("plan", JSONArray(plan))
            writeMetric("item5-inbox-10000", metric)
            assertTrue("history MAX must use the index: $plan", planHasIndex)
        }
        // Concurrent history appends get distinct contiguous positions and keep each session independent.
        SessionInbox(JdbcSqliteDatabase(file)).use { inbox ->
            val pool = Executors.newFixedThreadPool(8)
            try {
                val tasks = (1..64).map { i -> pool.submit<Boolean> {
                    inbox.appendOnce(info.id, "concurrent-$i", SessionMessage("concurrent-$i",
                        JSONObject().put("role", "assistant").put("content", "并发 $i"),
                        JSONObject().put("kind", "native-session")))
                } }
                assertTrue(tasks.all { it.get(5, TimeUnit.SECONDS) })
            } finally { pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)) }
            val rows = JdbcSqliteDatabase(file).use { db -> db.withSession { session ->
                session.query("SELECT history_order,id FROM session_message WHERE session=? AND box='history' AND id LIKE 'concurrent-%' ORDER BY history_order", info.id)
                    .map { it.long(0) to it.text(1) }
            } }
            assertEquals(64, rows.size)
            assertEquals(rows.size, rows.map { it.first }.toSet().size)
            assertEquals((10_003L..10_066L).toList(), rows.map { it.first })
        }
    }

    @Test fun acknowledgementFailureDoesNotEraseTheDurablyQueuedMessage() {
        SessionInbox(JdbcSqliteDatabase(file())).use { inbox ->
            val wakes=AtomicInteger();val d=AgentDelivery(inbox) { _,_->wakes.incrementAndGet() };val target=d.ensure(info)
            assertThrows(IllegalStateException::class.java) {
                d.prompt(target,"input","committed",DeliveryMode.Steer,accepted={error("lost producer acknowledgement")})
            }
            d.prompt(target,"input","retry",DeliveryMode.Steer)
            assertEquals(1,wakes.get())
            assertEquals("committed",inbox.messages(info.id,SessionBox.nextStep).single().message().getString("content"))
        }
    }
    @Test fun sourceRecognitionIncludesLegacySourcesWithoutTreatingArbitraryUsersAsRelays() {
        SessionInbox(JdbcSqliteDatabase(file())).use { inbox ->
            val d=AgentDelivery(inbox) { _, _ -> };val target=d.ensure(info)
            val body=JSONObject().put("role","user").put("content","original")
            inbox.append(info.id,SessionMessage("legacy-rpc",body,JSONObject().put("kind","user").put("rpcId",com.mindtravel.reduction.plugin.harness.superagent.core.key("rpc"))),SessionBox.history)
            inbox.append(info.id,SessionMessage(d.promptedId("plugin"),body,JSONObject().put("kind","plugin").put("plugin","dsh-superagent")),SessionBox.nextTurn)
            inbox.append(info.id,SessionMessage("real-person",body,JSONObject().put("kind","user")),SessionBox.history)
            assertTrue(d.holds(target,"rpc"));assertTrue(d.holds(target,"plugin"));assertFalse(inbox.holds(info.id,"real-person"))
            d.prompt(target,"rpc","duplicate",DeliveryMode.Steer);d.prompt(target,"plugin","duplicate",DeliveryMode.Steer)
            assertTrue(inbox.messages(info.id,SessionBox.nextStep).isEmpty())
        }
    }
    @Test fun sessionsAreIsolatedAndStoredJsonIsDetached() {
        SessionInbox(JdbcSqliteDatabase(file())).use { inbox ->
            val d=AgentDelivery(inbox) { _, _ -> };val one=d.ensure(info);val two=d.ensure(info.copy(id="worker-two",directory="/workspace/two"))
            d.prompt(one,"same","one",DeliveryMode.Steer);d.prompt(two,"same","two",DeliveryMode.Queue)
            val first=inbox.messages(info.id,SessionBox.nextStep).single()
            first.message().put("content","mutation");first.source().put("kind","user")
            assertEquals("one",inbox.messages(info.id,SessionBox.nextStep).single().message().getString("content"))
            assertEquals("relay",first.source().getString("form"))
            assertEquals("two",inbox.messages(two.info.id,SessionBox.nextTurn).single().message().getString("content"))
        }
    }
    @Test fun existingSessionCannotBeMovedToAnotherWorkspaceOrRole() {
        SessionInbox(JdbcSqliteDatabase(file())).use { inbox ->
            inbox.ensure(info)
            assertThrows(IllegalArgumentException::class.java) { inbox.ensure(info.copy(directory="/other")) }
            assertThrows(IllegalArgumentException::class.java) { inbox.ensure(info.copy(role=SessionRole.orchestrator)) }
            assertEquals(info,inbox.session(info.id))
            assertEquals("Renamed",inbox.ensure(info.copy(title="Renamed")).title)
        }
    }
    @Test fun unrelatedDatabaseIsRejectedWithoutChangingIt() {
        val file=file()
        JdbcSqliteDatabase(file).use { db->db.withSession { it.execute("CREATE TABLE personal_data(value TEXT)");it.execute("INSERT INTO personal_data VALUES('keep')") } }
        val before=file.readBytes()
        assertThrows(IllegalArgumentException::class.java) { SessionInbox(JdbcSqliteDatabase(file)) }
        assertArrayEquals(before,file.readBytes())
    }
    @Test fun schedulerFailureIsRetriedBeforeTheProducerCanBeAcknowledged() {
        SessionInbox(JdbcSqliteDatabase(file())).use { inbox ->
            val attempts=AtomicInteger();val accepted=AtomicInteger()
            val d=AgentDelivery(inbox) { _,_->if(attempts.incrementAndGet()==1)throw RejectedExecutionException("scheduler unavailable") }
            val target=d.ensure(info)
            assertThrows(RejectedExecutionException::class.java) {
                d.prompt(target,"retry","original",DeliveryMode.Steer,accepted={accepted.incrementAndGet()})
            }
            assertEquals(0,accepted.get());assertEquals(1,inbox.messages(info.id,SessionBox.nextStep).size)
            d.prompt(target,"retry","retry text",DeliveryMode.Steer,accepted={accepted.incrementAndGet()})
            assertEquals(2,attempts.get());assertEquals(1,accepted.get())
            d.prompt(target,"retry","third",DeliveryMode.Steer)
            assertEquals(2,attempts.get())
            assertEquals("original",inbox.messages(info.id,SessionBox.nextStep).single().message().getString("content"))
        }
    }
    @Test fun anotherProducerWithTheSameMessageIdCannotSuppressThisProducer() {
        SessionInbox(JdbcSqliteDatabase(file())).use { inbox ->
            val wakes=AtomicInteger();val d=AgentDelivery(inbox) { _,_->wakes.incrementAndGet() };val target=d.ensure(info)
            for((index,plugin) in listOf("another-plugin",null).withIndex()) {
                val request="collision-$index";val id=d.promptedId(request)
                val other=JSONObject().put("kind","plugin").apply { if(plugin!=null)put("plugin",plugin) }
                inbox.append(info.id,SessionMessage(id,JSONObject().put("role","user").put("content","other"),other),SessionBox.history)
                d.prompt(target,request,"real source",DeliveryMode.Steer)
                assertTrue(d.holds(target,request))
            }
            assertEquals(2,wakes.get())
            assertEquals(2,inbox.messages(info.id,SessionBox.nextStep).size)
            assertEquals(2,inbox.messages(info.id,SessionBox.history).size)
            inbox.beginStep(info.id,false)
            assertEquals(4,inbox.messages(info.id,SessionBox.history).size)
        }
    }
}
