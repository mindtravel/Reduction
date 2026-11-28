package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.journal.LedgerSql
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Human-owned delivery orders. Members are references, never copies of staff input or authority. */
class WorkOrders(file: File) {
    private val db = JdbcLedger(file)

    init {
        db.transaction { sql ->
            sql.execute("CREATE TABLE IF NOT EXISTS delivery_order(id TEXT PRIMARY KEY, project TEXT NOT NULL, title TEXT NOT NULL, deliverable TEXT NOT NULL, acceptance TEXT NOT NULL, topic TEXT NOT NULL, stage TEXT NOT NULL CHECK(stage IN ('open','review','done')), updated INTEGER NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS member(target TEXT PRIMARY KEY, source_project TEXT NOT NULL, order_id TEXT NOT NULL REFERENCES delivery_order(id))")
            sql.execute("CREATE INDEX IF NOT EXISTS member_order ON member(order_id)")
            sql.execute("CREATE TABLE IF NOT EXISTS order_evidence(request TEXT PRIMARY KEY, order_id TEXT NOT NULL REFERENCES delivery_order(id), root TEXT NOT NULL, source TEXT NOT NULL, note TEXT NOT NULL, target TEXT NOT NULL, at INTEGER NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS super_question(id TEXT PRIMARY KEY, project TEXT NOT NULL, root TEXT NOT NULL, prompt TEXT NOT NULL, choices TEXT NOT NULL)")
            if(sql.rows("PRAGMA table_info(super_question)").none { it[1]=="recipient" })
                sql.execute("ALTER TABLE super_question ADD COLUMN recipient TEXT NOT NULL DEFAULT 'super'")
            if(sql.rows("PRAGMA table_info(super_question)").none { it[1]=="subject_context" })
                sql.execute("ALTER TABLE super_question ADD COLUMN subject_context TEXT NOT NULL DEFAULT ''")
            sql.execute("CREATE TABLE IF NOT EXISTS workspace_origin(singleton INTEGER PRIMARY KEY CHECK(singleton=1), token TEXT NOT NULL)")
            sql.execute("INSERT OR IGNORE INTO workspace_origin VALUES(1,?)",java.util.UUID.randomUUID().toString())
            sql.execute("CREATE TABLE IF NOT EXISTS question_wording(version TEXT PRIMARY KEY, text TEXT NOT NULL)")
            if(sql.rows("PRAGMA table_info(question_wording)").none { it[1]=="kind" })
                sql.execute("ALTER TABLE question_wording ADD COLUMN kind TEXT NOT NULL DEFAULT ''")
            if(sql.rows("PRAGMA table_info(question_wording)").none { it[1]=="format" })
                sql.execute("ALTER TABLE question_wording ADD COLUMN format INTEGER NOT NULL DEFAULT 1")
            sql.execute("CREATE TABLE IF NOT EXISTS user_answer(version TEXT PRIMARY KEY, answer TEXT NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS answer_delivery(version TEXT PRIMARY KEY REFERENCES user_answer(version), project TEXT NOT NULL, scope TEXT NOT NULL, origin TEXT NOT NULL, pending TEXT NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS question_archive(version TEXT PRIMARY KEY, project TEXT NOT NULL, item TEXT NOT NULL, source TEXT NOT NULL, prompt TEXT NOT NULL, at INTEGER NOT NULL)")
            val answerColumns=sql.rows("PRAGMA table_info(user_answer)").map { it[1] }
            if("shown_question" !in answerColumns)sql.execute("ALTER TABLE user_answer ADD COLUMN shown_question TEXT")
            if("source_question" !in answerColumns)sql.execute("ALTER TABLE user_answer ADD COLUMN source_question TEXT")
            sql.execute("CREATE INDEX IF NOT EXISTS evidence_order ON order_evidence(order_id,root,at)")
        }
    }

    val origin:String = db.transaction { sql -> sql.rows("SELECT token FROM workspace_origin WHERE singleton=1").single().first() }

    fun saveQuestion(id:String,project:String,root:String,prompt:String,choices:JSONArray,recipient:String,subjectContext:String) = db.transaction { sql ->
        sql.execute("INSERT INTO super_question(id,project,root,prompt,choices,recipient,subject_context) VALUES(?,?,?,?,?,?,?) " +
            "ON CONFLICT(id) DO UPDATE SET subject_context=excluded.subject_context WHERE super_question.subject_context='' AND excluded.subject_context!=''",
            id,project,root,prompt,choices.toString(),recipient,subjectContext)
    }

    fun pendingQuestions(project:String,root:String):List<JSONObject> = db.transaction { sql ->
        sql.rows("SELECT id,prompt,choices,recipient,subject_context FROM super_question WHERE project=? AND root=? AND NOT EXISTS "+
            "(SELECT 1 FROM user_answer WHERE version=super_question.id) AND NOT EXISTS " +
            "(SELECT 1 FROM question_archive WHERE version=super_question.id) ORDER BY rowid",project,root).map { row ->
            JSONObject().put("project",project).put("order",row[0]).put("version",row[0]).put("subject",if(row[3]=="chief")"mention" else "chat")
                .put("kind","input").put("title",row[1]).put("text",row[1]).put("context","").put("choices",JSONArray(row[2]))
                .put("subjectContext",row[4])
        }
    }
    data class Wording(val kind:String,val text:String)
    fun wording(version:String):Wording? = db.transaction { sql ->
        sql.rows("SELECT kind,text FROM question_wording WHERE version=? AND format=2",version).singleOrNull()?.let { Wording(it[0],it[1]) }
    }
    fun saveWording(copy:Map<String,Wording>) = db.transaction { sql ->
        for((version,wording) in copy)sql.execute("INSERT INTO question_wording(version,kind,text,format) VALUES(?,?,?,2) ON CONFLICT(version) DO UPDATE SET kind=excluded.kind,text=excluded.text,format=2 WHERE question_wording.format<2",version,wording.kind,wording.text)
    }

    fun answer(version:String):String? = db.transaction { sql ->
        sql.rows("SELECT answer FROM user_answer WHERE version=?",version).singleOrNull()?.first()
    }
    fun archivedSources(project: String): Set<String> = db.transaction { sql ->
        sql.rows("SELECT source FROM question_archive WHERE project=?",project).map { it.single() }.toSet()
    }
    fun archivedItem(version: String): List<String>? = db.transaction { sql ->
        sql.rows("SELECT project,item FROM question_archive WHERE version=?",version).singleOrNull()
    }
    fun archive(q: JSONObject) = db.transaction { sql ->
        val version = q.getString("version")
        sql.execute("INSERT INTO question_archive(version,project,item,source,prompt,at) VALUES(?,?,?,?,?,?)",
            version,q.getString("project"),q.getString("order"),q.optString("sourceVersion",version),q.getString("text"),System.currentTimeMillis().toString())
    }
    data class AnswerBinding(val project: String, val scope: String, val origin: String)
    data class AnswerDelivery(val version: String, val binding: AnswerBinding, val message: String, val note: String)

    fun markAnswered(version:String, answer:String, shown:String, original:String, delivery: AnswerDelivery? = null) = db.transaction { sql ->
        sql.execute("INSERT INTO user_answer(version,answer,shown_question,source_question) VALUES(?,?,?,?)",version,answer,shown,original)
        if (delivery != null) {
            require(delivery.version == version)
            val binding = delivery.binding
            val receipt = JSONArray(answer)
            require(receipt.getString(0) == binding.project && receipt.getString(3) == delivery.note)
            sql.execute("INSERT INTO answer_delivery(version,project,scope,origin,pending) VALUES(?,?,?,?,?)",
                version, binding.project, binding.scope, binding.origin, delivery.message)
        }
    }

    fun answerBinding(version: String): AnswerBinding? = db.transaction { sql ->
        sql.rows("SELECT project,scope,origin FROM answer_delivery WHERE version=?", version).singleOrNull()
            ?.let { AnswerBinding(it[0], it[1], it[2]) }
    }

    fun pendingDeliveries(): List<AnswerDelivery> = db.transaction { sql ->
        sql.rows("SELECT d.version,d.project,d.scope,d.origin,d.pending,a.answer FROM answer_delivery d JOIN user_answer a ON a.version=d.version WHERE d.pending<>'' ORDER BY d.rowid").map {
            AnswerDelivery(it[0], AnswerBinding(it[1], it[2], it[3]), it[4], JSONArray(it[5]).getString(3))
        }
    }

    fun finishDelivery(version: String) = db.transaction { sql ->
        sql.execute("UPDATE answer_delivery SET pending='' WHERE version=?", version)
    }

    fun byTitle(project:String,title:String):String? = db.transaction { sql ->
        val matches=sql.rows("SELECT id FROM delivery_order WHERE project=? AND title=?",project,title)
        require(matches.size<=1) { "当前工作区有同名工单，请先区分摘要" }
        matches.singleOrNull()?.first()
    }

    private fun LedgerSql.link(project:String,id:String,target:String) {
        val old=rows("SELECT order_id FROM member WHERE target=?",target).singleOrNull()
        if(old==null)execute("INSERT INTO member(target,source_project,order_id) VALUES(?,?,?)",target,project,id)
        else require(old[0]==id) { "这次尝试已经归入另一张工单" }
    }

    fun addEvidence(project:String,id:String,root:String,request:String,source:String,note:String,target:String) {
        require(source in setOf("test","feedback","delivery") && note.isNotBlank() && note.length<=6000)
        db.transaction { sql ->
            require(sql.rows("SELECT id FROM delivery_order WHERE project=? AND id=?",project,id).isNotEmpty()) { "工作区找不到该工单" }
            val existing=sql.rows("SELECT order_id,root,source,note,target FROM order_evidence WHERE request=?",request).singleOrNull()
            if(existing==null){
                val now=System.currentTimeMillis().toString()
                sql.execute("INSERT INTO order_evidence(request,order_id,root,source,note,target,at) VALUES(?,?,?,?,?,?,?)",request,id,root,source,note,target,now)
                sql.execute("UPDATE delivery_order SET updated=? WHERE id=?",now,id)
            } else require(existing==listOf(id,root,source,note,target)) { "此回执已登记其他内容" }
            if(target.isNotEmpty())sql.link(project,id,target)
        }
    }

    fun evidence(id:String,root:String) = db.transaction { sql ->
        JSONArray(sql.rows("SELECT at,source,note,target FROM order_evidence WHERE order_id=? AND root=? ORDER BY at,request",id,root)
            .map { row -> JSONObject().put("at",row[0].toLong()).put("source",row[1]).put("note",row[2]).put("target",row[3]) })
    }

    fun reviewEvidence(order: String, root: String, before: Long?): JSONObject = db.transaction { sql ->
        val rows = sql.rows("SELECT rowid,at,source,note FROM order_evidence WHERE order_id=? AND root=? AND rowid<? ORDER BY rowid DESC LIMIT 6",
            order,root,(before ?: Long.MAX_VALUE).toString())
        JSONObject().put("items",JSONArray(rows.take(5).map { row ->
            JSONObject().put("at",row[1].toLong()).put("source",row[2]).put("note",row[3])
        })).apply { if(rows.size>5) put("next",rows[4][0]) }
    }

    fun labels(project:String):List<String> = db.transaction { sql ->
        sql.rows("SELECT id FROM delivery_order WHERE project=?",project).map { it[0] }
    }

    fun membersByOrder(): Map<String,List<String>> = db.transaction { sql ->
        sql.rows("SELECT order_id,target FROM member ORDER BY order_id,target").groupBy({ it[0] },{ it[1] })
    }

    fun rows(project: String?): List<JSONObject> = db.transaction { sql ->
        val query = "SELECT o.id,o.project,o.title,o.topic,o.stage,o.updated,count(m.target),EXISTS(SELECT 1 FROM order_evidence e WHERE e.order_id=o.id) FROM delivery_order o LEFT JOIN member m ON m.order_id=o.id" +
            (if (project==null) "" else " WHERE o.project=?") + " GROUP BY o.id ORDER BY o.id"
        sql.rows(query,*listOfNotNull(project).toTypedArray()).map { r ->
            JSONObject().put("kind","order").put("id",r[0]).put("project",r[1]).put("title",r[2]).put("topic",r[3])
                .put("status",when(r[4]) { "done" -> "已验收"; "review" -> "待验收"; else -> if(r[7]=="1")"待处理" else "待开始" })
                .put("updated",r[5].toLong()).put("count",r[6].toInt())
        }
    }

    fun applyProgress(order:JSONObject,executions:List<JSONObject>) {
        if(order.getString("status")=="已验收")return
        val latest = executions.filter { it.getString("status")=="done" && it.getString("goal")==order.getString("title") }
            .maxByOrNull { it.optLong("reportSeq") }
        if (order.getString("status")=="待验收" && latest?.has("reviewDecision")!=true) return
        val states=executions.filterNot { it.has("supersededBy") }.map { if(it.optBoolean("awaitingApproval"))"待验收" else it.getString("status") }.toSet()
        val status=when {
            "running" in states -> "进行中"
            "queued" in states -> "待执行"
            "paused" in states -> "待处理"
            latest?.optString("reviewDecision")=="accepted" -> "已验收"
            latest?.optString("reviewDecision")=="returned" -> "待处理"
            "待验收" in states || latest!=null -> "待验收"
            "done" in states -> "待处理"
            else -> order.getString("status")
        }
        order.put("status",status)
    }

    fun detail(project: String, id: String) = db.transaction { sql ->
        val r=sql.rows("SELECT title,deliverable,acceptance,stage FROM delivery_order WHERE id=? AND project=?",id,project)
            .singleOrNull() ?: error("当前工作区找不到这张工单")
        val members=sql.rows("SELECT target,source_project FROM member WHERE order_id=? ORDER BY target",id)
        JSONObject().put("id",id).put("title",r[0]).put("deliverable",r[1]).put("acceptance",r[2]).put("stage",r[3])
            .put("members",JSONArray(members.map { JSONObject().put("target",it[0]).put("sourceProject",it[1]) }))
    }
}
