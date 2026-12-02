package com.mindtravel.reduction.runtime.api.storage

import org.json.JSONObject

/** All work in a block runs against one SQLite transaction, including its commit or rollback. */
interface LedgerSql {
    fun execute(sql: String, vararg values: String)
    fun scan(sql: String, vararg values: String, visit: (List<String>) -> Unit)
    fun rows(sql: String, vararg values: String): List<List<String>> =
        buildList { scan(sql, *values) { add(it) } }
}
interface LedgerConnection { fun <T> transaction(work: (LedgerSql) -> T): T }

data class EvidenceWake(val proof: Int, val source: Int, val revision: Long, val item: Int)
data class UserReviewReceipt(val id: String, val request: String, val result: String)

interface RunLedger {
    val authority: String
    fun load(): JSONObject?
    fun commit(snapshot: JSONObject, wakes: List<EvidenceWake>, handled: List<Int>, receipt: UserReviewReceipt?)
    fun pending(): List<EvidenceWake>
    fun receipt(id: String): UserReviewReceipt?
}
