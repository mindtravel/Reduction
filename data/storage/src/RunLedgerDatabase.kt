package com.mindtravel.reduction.core.journal

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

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

/** The installation owns one authoritative SQLite ledger. */
class RunLedgerDatabase(private val connection: LedgerConnection) {
    private var generation = 0L
    val authority: String
    init {
        authority = connection.transaction { db ->
            val version = db.rows("PRAGMA user_version").single().single().toInt()
            require(version in 0..1) { "Unsupported harness database schema $version" }
            if (version == 0) {
                db.execute("CREATE TABLE ledger(id INTEGER PRIMARY KEY CHECK(id=1), authority TEXT NOT NULL, generation INTEGER NOT NULL, metadata TEXT NOT NULL)")
                db.execute("INSERT INTO ledger VALUES(1,?,0,'')", UUID.randomUUID().toString())
                db.execute("CREATE TABLE attempts(number INTEGER PRIMARY KEY, digest TEXT NOT NULL)")
                db.execute("CREATE TABLE payload(number INTEGER NOT NULL, part INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY(number,part))")
                db.execute("CREATE TABLE evidence_wakes(proof INTEGER PRIMARY KEY, source INTEGER NOT NULL, revision INTEGER NOT NULL, item INTEGER NOT NULL, handled INTEGER NOT NULL DEFAULT 0)")
                db.execute("CREATE TABLE user_reviews(id TEXT PRIMARY KEY, request TEXT NOT NULL, result TEXT NOT NULL)")
                db.execute("PRAGMA user_version=1")
            }
            db.rows("SELECT authority FROM ledger WHERE id=1").single().single()
        }
    }

    fun load(): JSONObject? = connection.transaction { db ->
        val meta = db.rows("SELECT generation,length(metadata) FROM ledger WHERE id=1").single()
        generation = meta[0].toLong()
        if (generation == 0L) return@transaction null
        val rows = JSONArray()
        var previous = ""
        val entry = StringBuilder()
        db.scan("SELECT number,body FROM payload ORDER BY number,part") { (number, body) ->
            if (number != previous && entry.isNotEmpty()) { rows.put(JSONObject(entry.toString())); entry.setLength(0) }
            entry.append(body)
            previous = number
        }
        if (entry.isNotEmpty()) rows.put(JSONObject(entry.toString()))
        val metadata = buildString {
            for (start in 1..meta[1].toInt() step 65536) {
                append(db.rows("SELECT substr(metadata,?,65536) FROM ledger WHERE id=1", start.toString()).single().single())
            }
        }
        JSONObject(metadata).put("runs", rows)
    }

    /** A stale second host process must reopen the ledger before it may write. */
    fun commit(snapshot: JSONObject, wakes: List<EvidenceWake>, handled: List<Int>, receipt: UserReviewReceipt?) {
        connection.transaction { db ->
            val current = db.rows("SELECT generation FROM ledger WHERE id=1").single().single().toLong()
            check(current == generation) { "Harness ledger changed in another process. Reopen this host." }
            val old = db.rows("SELECT number,digest FROM attempts").associate { it[0] to it[1] }.toMutableMap()
            val runs = snapshot.getJSONArray("runs")
            for (i in 0 until runs.length()) {
                val run = runs.getJSONObject(i)
                val id = run.getInt("number").toString()
                val encoded = run.toString()
                val digest = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray()).joinToString("") { "%02x".format(it) }
                if (old.remove(id) == digest) continue
                db.execute("INSERT OR REPLACE INTO attempts VALUES(?,?)", id, digest)
                db.execute("DELETE FROM payload WHERE number=?", id)
                // Keep every row below Android's cursor-window limit, including delivery images.
                var start = 0
                var part = 0
                while (start < encoded.length) {
                    var end = minOf(start + 65536, encoded.length)
                    if (end < encoded.length && encoded[end - 1].isHighSurrogate()) end--
                    db.execute("INSERT INTO payload VALUES(?,?,?)", id, (part++).toString(), encoded.substring(start, end))
                    start = end
                }
            }
            for (id in old.keys) {
                db.execute("DELETE FROM attempts WHERE number=?", id)
                db.execute("DELETE FROM payload WHERE number=?", id)
            }
            val meta = JSONObject()
            for (key in snapshot.keys()) if (key != "runs") meta.put(key, snapshot.get(key))
            db.execute("UPDATE ledger SET metadata=?,generation=generation+1 WHERE id=1", meta.toString())
            for (wake in wakes) db.execute("INSERT OR IGNORE INTO evidence_wakes(proof,source,revision,item) VALUES(?,?,?,?)",
                wake.proof.toString(), wake.source.toString(), wake.revision.toString(), wake.item.toString())
            for (id in handled) db.execute("UPDATE evidence_wakes SET handled=1 WHERE proof=?", id.toString())
            if (receipt != null) db.execute("INSERT INTO user_reviews VALUES(?,?,?)", receipt.id, receipt.request, receipt.result)
        }
        generation++
    }

    fun pending(): List<EvidenceWake> = connection.transaction { db ->
        db.rows("SELECT proof,source,revision,item FROM evidence_wakes WHERE handled=0 ORDER BY proof").map {
            EvidenceWake(it[0].toInt(), it[1].toInt(), it[2].toLong(), it[3].toInt())
        }
    }

    fun receipt(id: String): UserReviewReceipt? = connection.transaction { db ->
        db.rows("SELECT request,result FROM user_reviews WHERE id=?", id).singleOrNull()?.let { UserReviewReceipt(id, it[0], it[1]) }
    }
}
