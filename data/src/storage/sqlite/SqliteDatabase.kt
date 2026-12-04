package com.mindtravel.reduction.data.storage.sqlite

import com.mindtravel.reduction.runtime.api.storage.SqlRow
import com.mindtravel.reduction.runtime.api.storage.SqlSession
import com.mindtravel.reduction.runtime.api.storage.SqlValue
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.runtime.api.storage.SqliteDriver
import java.util.concurrent.CompletableFuture

/**
 * Shared transaction semantics across native drivers. The database serializes access,
 * while a session lease rejects use after its callback or from another thread.
 */
abstract class ManagedSqliteDatabase(private val report: (Throwable) -> Unit = {}) : SqliteDatabase {
    private val monitor = Any()
    private var driver: SqliteDriver? = null
    private var closed = false
    private var closeAttempt: CompletableFuture<Throwable?>? = null
    private var leases = 0
    private val callbacks = mutableListOf<MutableList<() -> Unit>>()
    protected abstract fun openDriver(): SqliteDriver
    private fun driver(): SqliteDriver {
        check(!closed) { "SQLite database is closed" }
        return driver ?: openDriver().also { driver = it }
    }
    private fun <T> leased(driver: SqliteDriver, work: (SqlSession) -> T): T {
        val owner = Thread.currentThread()
        var valid = true
        val lease = object : SqlSession {
            private fun checkLease() {
                check(valid && Thread.currentThread() === owner) { "SQL session expired or used from another thread" }
            }
            override fun execute(sql: String, parameters: List<SqlValue>) { checkLease(); driver.execute(sql, parameters) }
            override fun scan(sql: String, parameters: List<SqlValue>, visit: (SqlRow) -> Unit) {
                checkLease(); driver.scan(sql, parameters, visit)
            }
        }
        leases++
        try { return work(lease) } finally { valid = false; leases-- }
    }
    override fun <T> withSession(work: (SqlSession) -> T): T = synchronized(monitor) { leased(driver(), work) }
    override fun <T> transaction(work: (SqlSession) -> T): T {
        return synchronized(monitor) {
            var committed = emptyList<() -> Unit>()
            val db = driver()
            val depth = callbacks.size
            val name = "sqlite_scope_$depth"
            db.execute(if (depth == 0) "BEGIN IMMEDIATE" else "SAVEPOINT $name")
            callbacks.add(mutableListOf())
            val result = try {
                val value = leased(db, work)
                db.execute(if (depth == 0) "COMMIT" else "RELEASE $name")
                val actions = callbacks.removeAt(depth)
                if (depth == 0) committed = actions else callbacks.last().addAll(actions)
                value
            } catch (failure: Throwable) {
                try {
                    if (depth == 0) db.execute("ROLLBACK")
                    else { db.execute("ROLLBACK TO $name"); db.execute("RELEASE $name") }
                } catch (rollback: Throwable) { failure.addSuppressed(rollback) }
                while (callbacks.size > depth) callbacks.removeAt(callbacks.lastIndex)
                throw failure
            }
            // Keep command/callback order deterministic. Callbacks enqueue slow work.
            for (action in committed) try { action() } catch (failure: Throwable) { report(failure) }
            result
        }
    }
    override fun afterCommit(action: () -> Unit) {
        val immediate = synchronized(monitor) {
            check(!closed) { "SQLite database is closed" }
            if (callbacks.isNotEmpty()) { callbacks.last().add(action); false } else true
        }
        if (immediate) action()
    }
    override fun close() {
        var ownsAttempt = false
        var closingDriver: SqliteDriver? = null
        val attempt = synchronized(monitor) {
            check(callbacks.isEmpty() && leases == 0) { "Cannot close a database inside an active SQL scope" }
            val previous = closeAttempt
            if (previous != null && (!previous.isDone || previous.getNow(null) == null)) previous
            else CompletableFuture<Throwable?>().also {
                closed = true
                closingDriver = driver
                ownsAttempt = true
                closeAttempt = it
            }
        }
        if (ownsAttempt) {
            val failure = try {
                closingDriver?.close()
                synchronized(monitor) { driver = null }
                null
            } catch (failure: Throwable) { failure }
            // The attempt carries its original failure as data so every waiter observes
            // the same result, including a driver which itself throws CompletionException.
            attempt.complete(failure)
        }
        attempt.join()?.let { throw it }
    }
}
