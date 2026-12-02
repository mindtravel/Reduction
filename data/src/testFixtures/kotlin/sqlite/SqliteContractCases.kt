package com.mindtravel.reduction.data.sqlite.contract

import com.mindtravel.reduction.runtime.storage.SqlValue
import com.mindtravel.reduction.runtime.storage.SqliteDatabase

import com.mindtravel.reduction.data.sqlite.*
import java.io.File
import java.math.BigDecimal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** Shared, native SQLite behavior cases, called by JVM JUnit and Android instrumentation. */
object SqliteContractCases {
    private class Harness(val root: File, val factory: (File, (Throwable) -> Unit) -> SqliteDatabase) : AutoCloseable {
        val errors = mutableListOf<Throwable>()
        val trace = mutableListOf<Map<String, Any?>>()
        fun observed(event: String, state: String, proof: Any) { trace.add(mapOf("event" to event, "state" to state, "proof" to proof)) }
        private val opened = mutableListOf<SqliteDatabase>()
        val file = File(root, "database.sqlite3")
        fun open() = factory(file) { errors.add(it) }.also { opened.add(it) }
        val db by lazy { open() }
        fun table() = db.transaction { it.execute("CREATE TABLE item(id INTEGER PRIMARY KEY,value TEXT)") }
        override fun close() { opened.reversed().forEach { it.close() } }
    }
    private inline fun <reified T : Throwable> rejects(action: () -> Unit) {
        try { action() } catch (failure: Throwable) { check(failure is T) { "Expected " + T::class.java.name + ", got " + failure }; return }
        error("Expected " + T::class.java.name)
    }
    private val cases: Map<String, (Harness) -> Unit> = linkedMapOf(
        "SQL01" to { h ->
            val row = h.db.withSession { it.query("SELECT typeof(?),typeof(?),typeof(?),typeof(?),typeof(?)",
                "3", 3, 3.5, byteArrayOf(1), null).single() }
            check((0..4).map(row::text) == listOf("text", "integer", "real", "blob", "null"))
        },
        "SQL02" to { h ->
            val row = h.db.withSession { it.query("SELECT 3 < ?, 3 < ?, ? = 1", 3, "3", true).single() }
            check(row.long(0) == 0L && row.long(1) == 1L && row.long(2) == 1L) { "Numeric binds must not become TEXT" }
        },
        "SQL03" to { h ->
            val row = h.db.withSession { it.query("SELECT ?,?,?", null, "", 0).single() }
            check(row.isNull(0) && row.nullableText(0) == null && row.text(1) == "" && row.long(2) == 0L)
            rejects<IllegalStateException> { row.text(0) }
            rejects<IllegalStateException> { row.long(1) }
            rejects<IllegalStateException> { row.text(2) }
        },
        "SQL04" to { h ->
            val row = h.db.withSession { it.query("SELECT ?,?,?", Long.MAX_VALUE, Long.MIN_VALUE, 1.25).single() }
            check(row.long(0) == Long.MAX_VALUE && row.long(1) == Long.MIN_VALUE && row.real(2) == 1.25)
        },
        "SQL05" to { h ->
            val source = byteArrayOf(0, 1, -1)
            val parameter = SqlValue.Blob(source)
            source[0] = 9
            val row = h.db.withSession { it.query("SELECT ?", parameter).single() }
            val result = row.blob(0)
            check(result.contentEquals(byteArrayOf(0, 1, -1)))
            result[0] = 8
            check(row.blob(0).contentEquals(byteArrayOf(0, 1, -1)))
        },
        "SQL06" to { h ->
            h.table()
            val text = "中文🔬 '); DROP TABLE item; -- %_\\"
            h.db.transaction { it.execute("INSERT INTO item VALUES(?,?)", 1, text) }
            val rows = h.db.withSession { it.query("SELECT id,value FROM item") }
            check(rows.single().long(0) == 1L && rows.single().text(1) == text)
            val duplicates = h.db.withSession { it.query("SELECT 1 AS id,2 AS id").single() }
            rejects<IllegalArgumentException> { duplicates.value("id") }
            check(duplicates.long(1) == 2L)
        },
        "SQL07" to { h ->
            h.table()
            val actions = mutableListOf<String>()
            h.db.transaction { outer ->
                outer.execute("INSERT INTO item VALUES(1,'outer')")
                h.observed("DB01", "Outer", outer.query("SELECT COUNT(*) FROM item").single().long(0))
                h.db.afterCommit { actions.add("outer") }
                rejects<IllegalStateException> {
                    h.db.transaction { inner ->
                        inner.execute("INSERT INTO item VALUES(2,'inner')")
                        h.observed("DB02", "Nested", inner.query("SELECT COUNT(*) FROM item").single().long(0))
                        h.db.afterCommit { actions.add("inner") }
                        error("rollback nested")
                    }
                }
                check(outer.query("SELECT COUNT(*) FROM item").single().long(0) == 1L)
                h.observed("DB04", "Outer", outer.query("SELECT COUNT(*) FROM item").single().long(0))
                check(actions.isEmpty())
                h.db.transaction { inner ->
                    inner.execute("INSERT INTO item VALUES(3,'next')")
                    h.observed("DB02", "Nested", inner.query("SELECT COUNT(*) FROM item").single().long(0))
                    h.db.afterCommit { actions.add("next") }
                }
                h.observed("DB03", "Outer", outer.query("SELECT COUNT(*) FROM item").single().long(0))
            }
            check(actions == listOf("outer", "next"))
            check(h.open().withSession { it.query("SELECT id FROM item ORDER BY id").map { row -> row.long(0) } } == listOf(1L, 3L))
            h.observed("DB05", "Ready", actions.toList())
        },
        "SQL08" to { h ->
            h.table()
            var observed = false
            h.db.transaction {
                it.execute("INSERT INTO item VALUES(1,'committed')")
                h.db.afterCommit {
                    check(h.open().withSession { other -> other.query("SELECT value FROM item").single().text(0) } == "committed")
                    observed = true
                    error("callback failure")
                }
                check(!observed)
            }
            check(observed && h.errors.single().message == "callback failure")
        },
        "SQL09" to { h ->
            h.table()
            var called = false
            rejects<IllegalStateException> {
                h.db.transaction {
                    h.observed("DB01", "Outer", it.query("SELECT COUNT(*) FROM item").single().long(0))
                    h.db.transaction { inner ->
                        inner.execute("INSERT INTO item VALUES(1,'discard')")
                        h.observed("DB02", "Nested", inner.query("SELECT COUNT(*) FROM item").single().long(0))
                        h.db.afterCommit { called = true }
                    }
                    h.observed("DB03", "Outer", it.query("SELECT COUNT(*) FROM item").single().long(0))
                    error("rollback outer")
                }
            }
            check(!called)
            check(h.open().withSession { it.query("SELECT COUNT(*) FROM item").single().long(0) } == 0L)
            h.observed("DB06", "Ready", mapOf("persistedRows" to 0, "callbackCalled" to called))
        },
        "SQL10" to { h ->
            val escaped = h.db.withSession { it }
            rejects<IllegalStateException> { escaped.query("SELECT 1") }
            h.db.withSession { session ->
                val result = AtomicReference<Throwable?>()
                val worker = Thread {
                    try { session.query("SELECT 1") } catch (failure: Throwable) { result.set(failure) }
                }
                worker.start(); worker.join(2_000)
                check(!worker.isAlive && result.get() is IllegalStateException)
                check(session.query("SELECT 1").single().long(0) == 1L)
            }
        },
        "SQL11" to { h ->
            h.table()
            h.db.transaction { it.execute("INSERT INTO item VALUES(1,'a'),(2,'b')") }
            h.db.withSession { session ->
                rejects<IllegalStateException> { h.db.close() }
                rejects<IllegalStateException> { session.scan("SELECT * FROM item", emptyList()) { error("visitor failed") } }
                session.execute("DROP TABLE item")
            }
            h.db.close(); h.db.close()
            h.observed("DB07", "Closed", "close returned")
            rejects<IllegalStateException> { h.db.withSession { it.query("SELECT 1") } }
            h.observed("DB08", "Closed", "subsequent query rejected")
        },
        "SQL12" to { h ->
            h.table()
            val pool = Executors.newFixedThreadPool(2)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val secondAttempted = CountDownLatch(1)
            try {
                val first = pool.submit {
                    h.db.transaction { it.execute("INSERT INTO item VALUES(1,'first')"); entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
                }
                check(entered.await(3, TimeUnit.SECONDS))
                val second = pool.submit {
                    secondAttempted.countDown()
                    h.db.transaction { it.execute("INSERT INTO item VALUES(2,'second')") }
                }
                check(secondAttempted.await(3, TimeUnit.SECONDS))
                rejects<TimeoutException> { second.get(100, TimeUnit.MILLISECONDS) }
                release.countDown()
                first.get(3, TimeUnit.SECONDS); second.get(3, TimeUnit.SECONDS)
                check(h.db.withSession { it.query("SELECT COUNT(*) FROM item").single().long(0) } == 2L)
            } finally { release.countDown(); pool.shutdownNow(); check(pool.awaitTermination(3, TimeUnit.SECONDS)) }
        },
        "SQL13" to { h ->
            h.table()
            h.db.withSession { session ->
                for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, BigDecimal("1.0"), mapOf("secret" to "value")))
                    rejects<IllegalArgumentException> { session.execute("INSERT INTO item VALUES(1,?)", value) }
                check(session.query("SELECT COUNT(*) FROM item").single().long(0) == 0L)
            }
        },
        "SQL14" to { h ->
            h.db.withSession { session ->
                rejects<RuntimeException> { session.execute("SELECT 1") }
                check(session.query("PRAGMA busy_timeout=1234").single().long(0) == 1234L)
                check(session.query("SELECT 1").single().long(0) == 1L)
            }
        },
        "SQL15" to { h ->
            check(h.db.withSession { it.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").isEmpty() }) {
                "Opening a database must not add platform-specific application tables"
            }
        }
    )
    val ids: List<String> get() = cases.keys.toList()
    fun runCase(id: String, root: File, open: (File, (Throwable) -> Unit) -> SqliteDatabase): List<Map<String, Any?>> {
        val directory = File(root, id).canonicalFile
        require(directory.parentFile == root.canonicalFile)
        check(directory.mkdirs() || directory.isDirectory)
        return Harness(directory, open).use { cases.getValue(id)(it); it.trace.toList() }
    }
}
