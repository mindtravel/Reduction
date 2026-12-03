package com.mindtravel.reduction.plugin.harness.shared

import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import org.json.JSONArray
import org.json.JSONObject

/** Questions and their answer outbox in a single harness database. */
class QuestionStore(private val db: LedgerConnection) {
    data class AnswerBinding(val project: String, val scope: String, val origin: String)
    data class AnswerDelivery(val version: String, val binding: AnswerBinding, val message: String, val note: String)


    init {
        db.transaction { sql ->
            sql.execute("CREATE TABLE IF NOT EXISTS super_question(id TEXT PRIMARY KEY, project TEXT NOT NULL, " +
                "root TEXT NOT NULL, prompt TEXT NOT NULL, choices TEXT NOT NULL, recipient TEXT NOT NULL DEFAULT 'super', " +
                "subject_context TEXT NOT NULL DEFAULT '')")
            sql.execute("CREATE TABLE IF NOT EXISTS user_answer(version TEXT PRIMARY KEY, answer TEXT NOT NULL, " +
                "shown_question TEXT, source_question TEXT)")
            sql.execute("CREATE TABLE IF NOT EXISTS answer_delivery(version TEXT PRIMARY KEY REFERENCES user_answer(version), " +
                "project TEXT NOT NULL, scope TEXT NOT NULL, origin TEXT NOT NULL, pending TEXT NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS question_archive(version TEXT PRIMARY KEY, project TEXT NOT NULL, " +
                "item TEXT NOT NULL, source TEXT NOT NULL, prompt TEXT NOT NULL, at INTEGER NOT NULL)")
            val archiveColumns = sql.rows("PRAGMA table_info(question_archive)").map { it[1] }
            if ("origin" !in archiveColumns) sql.execute("ALTER TABLE question_archive ADD COLUMN origin TEXT")
            if ("restored_at" !in archiveColumns) sql.execute("ALTER TABLE question_archive ADD COLUMN restored_at INTEGER")
        }
    }

    fun save(version: String, project: String, scope: String, prompt: String, choices: JSONArray, recipient: String, subjectContext: String) =
        db.transaction { sql ->
            sql.execute("INSERT INTO super_question(id,project,root,prompt,choices,recipient,subject_context) VALUES(?,?,?,?,?,?,?) " +
                "ON CONFLICT(id) DO UPDATE SET subject_context=excluded.subject_context " +
                "WHERE super_question.subject_context='' AND excluded.subject_context!=''",
                version, project, scope, prompt, choices.toString(), recipient, subjectContext)
        }

    fun pending(project: String, scope: String, recipient: String? = null): List<JSONObject> = db.transaction { sql ->
        val filter = if (recipient == null) "" else " AND recipient=?"
        val arguments = (listOf(project, scope) + listOfNotNull(recipient)).toTypedArray()
        sql.rows("SELECT id,prompt,choices,recipient,subject_context FROM super_question WHERE project=? AND root=?" +
            filter + " AND NOT EXISTS (SELECT 1 FROM user_answer WHERE version=super_question.id)" +
            " AND NOT EXISTS (SELECT 1 FROM question_archive WHERE version=super_question.id AND restored_at IS NULL)" +
            " ORDER BY rowid", *arguments).map { row ->
            val subject = if (row[3] == "orchestrator") "mention" else "chat"
            JSONObject().put("project", project).put("order", row[0]).put("version", row[0])
                .put("subject", subject).put("kind", "input").put("title", row[1]).put("text", row[1])
                .put("context", "").put("choices", JSONArray(row[2])).put("subjectContext", row[4])
        }
    }

    fun answer(version: String): String? = db.transaction { it.answer(version) }

    fun recordAnswer(version: String, answer: String, shown: String, original: String, delivery: AnswerDelivery?) =
        db.transaction { it.recordAnswer(version, answer, shown, original, delivery) }

    fun archive(version: String, project: String, item: String, source: String, prompt: String) =
        db.transaction { it.archive(version, project, item, source, prompt, "") }

    /** The decision and optional conversation outbox are one SQLite commit across all hosts. */
    fun decide(version: String, binding: AnswerBinding, archive: Boolean, note: String, shownQuestion: String?): AnswerDelivery? =
        db.transaction { sql ->
            val question = sql.rows("SELECT prompt FROM super_question WHERE id=? AND project=? AND root=? AND recipient='super'",
                version, binding.project, binding.scope).singleOrNull()?.single() ?: error("问题已变化，请重新打开")
            require(shownQuestion == null || shownQuestion == question) { "问题已变化，请重新打开" }
            val decision = JSONArray(listOf(binding.project, version, if (archive) "archive" else "input", note)).toString()
            val prior = sql.answer(version)
            if (prior != null) {
                val delivery = sql.rows("SELECT project,scope,origin,pending FROM answer_delivery WHERE version=?", version).singleOrNull()
                require(!archive && prior == decision && delivery?.take(3) == listOf(binding.project,binding.scope,binding.origin)) {
                    "这一版问题已经答复"
                }
                return@transaction requireNotNull(delivery).last().takeIf(String::isNotEmpty)?.let { AnswerDelivery(version,binding,it,note) }
            }
            val archived = sql.archivedOrigin(version)
            if (archived != null) {
                require(archive && archived == binding.origin) { "这一版问题已经归档" }
                return@transaction null
            }
            if (archive) {
                sql.archive(version, binding.project, version, version, question, binding.origin)
                return@transaction null
            }
            val message = "助手的问题：" + question + "\n用户答复：" + note + "\n请按这次答复继续对话。"
            val delivery = AnswerDelivery(version, binding, message, note)
            sql.recordAnswer(version, decision, question, question, delivery)
            delivery
        }

    private fun LedgerSql.answer(version: String): String? =
        rows("SELECT answer FROM user_answer WHERE version=?", version).singleOrNull()?.single()

    private fun LedgerSql.archivedOrigin(version: String): String? =
        rows("SELECT coalesce(origin,'') FROM question_archive WHERE version=? AND restored_at IS NULL", version)
            .singleOrNull()?.single()

    private fun LedgerSql.archive(version: String, project: String, item: String, source: String,
                                  prompt: String, origin: String) {
        require(answer(version) == null) { "这一版问题已经答复" }
        execute("INSERT INTO question_archive(version,project,item,source,prompt,at,origin) VALUES(?,?,?,?,?,?,?) " +
            "ON CONFLICT(version) DO UPDATE SET restored_at=NULL, at=excluded.at, origin=excluded.origin " +
            "WHERE question_archive.restored_at IS NOT NULL",
            version, project, item, source, prompt, System.currentTimeMillis().toString(), origin)
    }

    private fun LedgerSql.recordAnswer(version: String, answer: String, shown: String, original: String,
                                       delivery: AnswerDelivery?) {
        require(archivedOrigin(version) == null) { "这一版问题已经归档" }
        if (delivery != null) {
            val receipt = JSONArray(answer)
            require(delivery.version == version && receipt.getString(0) == delivery.binding.project &&
                receipt.getString(3) == delivery.note)
        }
        execute("INSERT INTO user_answer(version,answer,shown_question,source_question) VALUES(?,?,?,?)",
            version, answer, shown, original)
        if (delivery != null) {
            val (project, scope, origin) = delivery.binding
            execute("INSERT INTO answer_delivery(version,project,scope,origin,pending) VALUES(?,?,?,?,?)",
                version, project, scope, origin, delivery.message)
        }
    }

    fun answerBinding(version: String): AnswerBinding? = db.transaction { sql ->
        sql.rows("SELECT project,scope,origin FROM answer_delivery WHERE version=?", version)
            .singleOrNull()?.let { AnswerBinding(it[0], it[1], it[2]) }
    }

    fun pendingDeliveries(): List<AnswerDelivery> = db.transaction { sql ->
        sql.rows("SELECT d.version,d.project,d.scope,d.origin,d.pending,a.answer FROM answer_delivery d " +
            "JOIN user_answer a ON a.version=d.version WHERE d.pending<>'' ORDER BY d.rowid").map { row ->
            AnswerDelivery(row[0], AnswerBinding(row[1], row[2], row[3]), row[4], JSONArray(row[5]).getString(3))
        }
    }

    fun finishDelivery(version: String) = db.transaction { sql ->
        sql.execute("UPDATE answer_delivery SET pending='' WHERE version=?", version)
    }
}
