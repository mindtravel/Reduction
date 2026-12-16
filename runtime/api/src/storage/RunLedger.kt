package com.mindtravel.reduction.runtime.api.storage

import org.json.JSONObject

/** All work in a block runs against one SQLite transaction, including its commit or rollback. */
interface LedgerSql {
    fun execute(sql: String, vararg values: String)
    fun scan(sql: String, vararg values: String, visit: (List<String>) -> Unit)
    fun rows(sql: String, vararg values: String): List<List<String>> =
        buildList { scan(sql, *values) { add(it) } }
}
interface LedgerConnection {
    /** Begins read work without taking the write lock; the first write upgrades the transaction. */
    fun <T> transaction(work: (LedgerSql) -> T): T

    /**
     * Begins a write transaction up front. Use only when the body has effects outside the database
     * before its first write, so a deferred upgrade must not run the body twice.
     */
    fun <T> writeTransaction(work: (LedgerSql) -> T): T = transaction(work)

    /** Closes any database resource owned by this connection; stateless connections do nothing. */
    fun close() {}
}

data class EvidenceWake(val proof: Int, val source: Int, val revision: Long, val item: Int)
data class UserReviewReceipt(val id: String, val request: String, val result: String)

interface RunLedger {
    val authority: String
    fun load(): JSONObject?
    fun commit(snapshot: JSONObject, wakes: List<EvidenceWake>, handled: List<Int>, receipt: UserReviewReceipt?)
    fun pending(): List<EvidenceWake>
    fun receipt(id: String): UserReviewReceipt?
}
