package com.mindtravel.reduction.plugin.harness.legacy.host.management

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import org.json.JSONObject
import java.util.UUID

/**
 * Durable coordination state for fixed management batches. It is deliberately separate from
 * tickets.sqlite3 and work-orders.sqlite3: a journal record never claims that another database
 * committed atomically. Owner receipts remain the authority for each item.
 */
class ManagementJournal(private val db: LedgerConnection) {

    init {
        db.transaction { sql ->
            sql.execute("CREATE TABLE IF NOT EXISTS management_operation(" +
                "operation_id TEXT PRIMARY KEY, action TEXT NOT NULL, snapshot TEXT NOT NULL, digest TEXT NOT NULL, " +
                "state TEXT NOT NULL, stop_reason TEXT, created INTEGER NOT NULL, updated INTEGER NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS management_item(" +
                "operation_id TEXT NOT NULL, ordinal INTEGER NOT NULL, target_key TEXT NOT NULL, action TEXT NOT NULL, " +
                "target TEXT NOT NULL, status TEXT NOT NULL, receipt TEXT, updated INTEGER NOT NULL, " +
                "PRIMARY KEY(operation_id,target_key))")
            sql.execute("CREATE INDEX IF NOT EXISTS management_item_operation ON management_item(operation_id,ordinal)")
            sql.execute("CREATE TABLE IF NOT EXISTS management_outbox(" +
                "id TEXT PRIMARY KEY, operation_id TEXT NOT NULL, target_key TEXT NOT NULL, kind TEXT NOT NULL, " +
                "payload TEXT NOT NULL, created INTEGER NOT NULL, delivered INTEGER NOT NULL DEFAULT 0)")
            sql.execute("CREATE INDEX IF NOT EXISTS management_outbox_pending ON management_outbox(delivered,created)")
        }
    }

    data class Operation(
        val operationId: String,
        val action: String,
        val snapshot: String,
        val digest: String,
        val state: OperationState,
        val stopReason: String?,
        val created: Long,
        val updated: Long
    )

    data class Item(
        val operationId: String,
        val ordinal: Int,
        val targetKey: String,
        val action: String,
        val target: String,
        val status: String,
        val receipt: String?,
        val updated: Long
    )

    fun operation(operationId: String): Operation? = db.transaction { sql ->
        sql.rows("SELECT operation_id,action,snapshot,digest,state,coalesce(stop_reason,''),created,updated " +
            "FROM management_operation WHERE operation_id=?", operationId).singleOrNull()?.let { row ->
            Operation(row[0], row[1], row[2], row[3], OperationState.parse(row[4]),
                row[5].takeIf(String::isNotEmpty), row[6].toLong(), row[7].toLong())
        }
    }

    /** MG01: freeze the exact selection and its digest once, before any owner transaction runs. */
    fun persist(snapshot: SelectionSnapshot): Operation =
        create(snapshot.operationId, snapshot.action, snapshot.toJson().toString(), snapshot.digest())

    /**
     * MG06: re-read the frozen plan and let each resource owner supply its already committed
     * receipt. Only missing items are filled; an item already recorded is never executed again.
     */
    fun reconcile(operationId: String, ownerReceipt: (ManagementTarget) -> ItemReceipt?): List<Item> {
        val operation = operation(operationId)
            ?: throw ManagementConflictException("找不到管理操作 $operationId")
        val snapshot = SelectionSnapshot.fromJson(JSONObject(operation.snapshot))
        for ((ordinal, target) in snapshot.targets.withIndex()) {
            if (item(operationId, target.key)?.receipt != null) continue
            ownerReceipt(target)?.let { saveItem(ordinal, it) }
        }
        return items(operationId)
    }

    /** Create once. Repeating the same operation ID with different facts is a conflict. */
    fun create(operationId: String, action: ManagementAction, snapshot: String, digest: String): Operation =
        db.transaction { sql ->
            val existing = sql.rows("SELECT operation_id,action,snapshot,digest,state,coalesce(stop_reason,''),created,updated " +
                "FROM management_operation WHERE operation_id=?", operationId).singleOrNull()
            if (existing != null) {
                val stored = Operation(existing[0], existing[1], existing[2], existing[3],
                    OperationState.parse(existing[4]), existing[5].takeIf(String::isNotEmpty),
                    existing[6].toLong(), existing[7].toLong())
                if (stored.action != action.wire || stored.digest != digest)
                    throw ManagementConflictException("同一操作编号已用于不同的动作、参数或目标")
                return@transaction stored
            }
            val now = System.currentTimeMillis()
            sql.execute("INSERT INTO management_operation(operation_id,action,snapshot,digest,state,stop_reason,created,updated) " +
                "VALUES(?,?,?,?,?,?,?,?)", operationId, action.wire, snapshot, digest,
                OperationState.PREPARED.wire, "", now.toString(), now.toString())
            Operation(operationId, action.wire, snapshot, digest, OperationState.PREPARED, null, now, now)
        }

    fun setState(operationId: String, state: OperationState, stopReason: String? = null) = db.transaction { sql ->
        sql.execute("UPDATE management_operation SET state=?,stop_reason=?,updated=? WHERE operation_id=?",
            state.wire, stopReason.orEmpty(), System.currentTimeMillis().toString(), operationId)
    }

    fun requestStop(operationId: String, reason: String) = db.transaction { sql ->
        sql.execute("UPDATE management_operation SET state=?,stop_reason=?,updated=? WHERE operation_id=? " +
            "AND state NOT IN (?,?)", OperationState.PAUSED.wire, reason, System.currentTimeMillis().toString(),
            operationId, OperationState.REJECTED.wire, OperationState.SETTLED.wire)
    }

    fun stopReason(operationId: String): String? = db.transaction { sql ->
        sql.rows("SELECT stop_reason FROM management_operation WHERE operation_id=?", operationId)
            .singleOrNull()?.first()?.takeIf(String::isNotEmpty)
    }

    fun clearStop(operationId: String) = db.transaction { sql ->
        sql.execute("UPDATE management_operation SET state=?,stop_reason='',updated=? WHERE operation_id=?",
            OperationState.APPLYING.wire, System.currentTimeMillis().toString(), operationId)
    }

    fun items(operationId: String): List<Item> = db.transaction { sql ->
        sql.rows("SELECT operation_id,ordinal,target_key,action,target,status,coalesce(receipt,''),updated " +
            "FROM management_item WHERE operation_id=? ORDER BY ordinal", operationId).map {
            Item(it[0], it[1].toInt(), it[2], it[3], it[4], it[5], it[6].takeIf(String::isNotEmpty), it[7].toLong())
        }
    }

    fun item(operationId: String, targetKey: String): Item? = db.transaction { sql ->
        sql.rows("SELECT operation_id,ordinal,target_key,action,target,status,coalesce(receipt,''),updated " +
            "FROM management_item WHERE operation_id=? AND target_key=?", operationId, targetKey).singleOrNull()?.let {
            Item(it[0], it[1].toInt(), it[2], it[3], it[4], it[5], it[6].takeIf(String::isNotEmpty), it[7].toLong())
        }
    }

    /**
     * Save one owner receipt. Replaying the exact same receipt is idempotent; changing the facts
     * behind an already recorded item is rejected instead of overwriting history.
     */
    fun saveItem(ordinal: Int, receipt: ItemReceipt): Item = db.transaction { sql ->
        val existing = sql.rows("SELECT operation_id,ordinal,target_key,action,target,status,coalesce(receipt,''),updated " +
            "FROM management_item WHERE operation_id=? AND target_key=?", receipt.operationId, receipt.targetKey)
            .singleOrNull()
        val json = receipt.toJson().toString()
        if (existing != null) {
            val stored = Item(existing[0], existing[1].toInt(), existing[2], existing[3], existing[4], existing[5],
                existing[6].takeIf(String::isNotEmpty), existing[7].toLong())
            if (stored.receipt == json) return@transaction stored
            if (stored.status == receipt.result.wire) return@transaction stored
            throw ManagementConflictException("同一操作项已登记不同的回执")
        }
        val now = System.currentTimeMillis()
        sql.execute("INSERT INTO management_item(operation_id,ordinal,target_key,action,target,status,receipt,updated) " +
            "VALUES(?,?,?,?,?,?,?,?)", receipt.operationId, ordinal.toString(), receipt.targetKey,
            receipt.action.wire, receipt.target.toJson().toString(), receipt.result.wire, json, now.toString())
        Item(receipt.operationId, ordinal, receipt.targetKey, receipt.action.wire,
            receipt.target.toJson().toString(), receipt.result.wire, json, now)
    }

    /** A small durable outbox for coordination-level notifications; owner outboxes remain separate. */
    fun enqueueNotification(operationId: String, targetKey: String, kind: String, payload: JSONObject): String =
        db.transaction { sql ->
            val id = UUID.randomUUID().toString()
            sql.execute("INSERT INTO management_outbox(id,operation_id,target_key,kind,payload,created,delivered) " +
                "VALUES(?,?,?,?,?,?,0)", id, operationId, targetKey, kind, payload.toString(),
                System.currentTimeMillis().toString())
            id
        }

    fun pendingNotifications(limit: Int = 100): List<JSONObject> = db.transaction { sql ->
        sql.rows("SELECT id,operation_id,target_key,kind,payload,created FROM management_outbox " +
            "WHERE delivered=0 ORDER BY created,id LIMIT ?", limit.toString()).map { row ->
            JSONObject().put("id", row[0]).put("operationId", row[1]).put("targetKey", row[2])
                .put("kind", row[3]).put("payload", JSONObject(row[4])).put("created", row[5].toLong())
        }
    }

    fun finishNotification(id: String) = db.transaction { sql ->
        sql.execute("UPDATE management_outbox SET delivered=1 WHERE id=?", id)
    }
}
