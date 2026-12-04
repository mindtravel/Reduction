package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceQuestions
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefOffice

import com.mindtravel.reduction.plugin.harness.shared.QuestionStore
import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import com.mindtravel.reduction.data.storage.JdbcLedger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifyWorkspaceQuestions(office: ChiefOffice, store: ChiefTickets, orders: WorkOrders,
    binding: File, oldBinding: File) {
    val project = "alpha"
    val sample = "请附上有权使用的原始样本，供重试时比对。"
    fun submit(parent: String = "", root: File = binding): String {
        val token = UUID.randomUUID().toString()
        val ticket = JSONObject().put("project",project).put("root",root.path).put("goal","same title")
            .put("sources",JSONArray()).put("topic","unknown")
        if (parent.isNotEmpty()) ticket.put("parentTicket",parent)
        return store.submit(token,token,ticket)
    }
    fun pause(id: String, text: String) = store.update(id) {
        it.put("status","paused").put("phase","等用户决定").put("error","missing input")
            .put("userQuestion",text).put("questionSource","chief")
    }
    fun finish(id: String, receipt: Boolean) = store.update(id) {
        val fulfilled = JSONArray()
        if (receipt) fulfilled.put(JSONObject().put("kind","text").put("subject","comparison")
            .put("receipt",JSONObject().put("kind","text").put("ref","n1").put("revision","test")))
        it.put("status","done").put("phase","已交付").put("summary","done").put("result","comparison")
            .put("deliveryProgress",JSONObject().put("missing",JSONArray()).put("fulfilled",fulfilled))
    }
    fun questions() = office.questions(project).objects().filterNot { it.optBoolean("answered") }.associateBy { it.getString("order") }
    fun archive(q: JSONObject) = office.answerQuestion(JSONObject().put("project",project)
        .put("order",q.getString("order")).put("version",q.getString("version"))
        .put("decision","archive").put("questionText",q.getString("text"))) { error("archive sent a message") }
    val first = submit()
    pause(first,sample)
    check(questions().getValue(first).getString("text")==sample)
    val similar = submit()
    pause(similar,sample)
    finish(submit(first,oldBinding),true)
    finish(submit(first),false)
    check(questions().keys.containsAll(listOf(first,similar)))
    val middle = submit(first)
    pause(middle,sample)
    val child = submit(middle)
    finish(child,true)
    check(questions().keys.intersect(setOf(first,middle,similar))==setOf(similar))
    check(store.detail(first).getString("userQuestion")==sample && store.detail(middle).getString("status")=="paused")
    val old = questions().getValue(similar)
    repeat(2) { archive(old) }
    check(similar !in questions() && orders.answer(old.getString("version"))==null)
    pause(similar,"请提供第二份样本。")
    check(questions().getValue(similar).getString("text")=="请提供第二份样本。")
    val scope=office.questionScope(project)
    val chat = office.askUser(project,"turn","选哪一份？",listOf("甲","乙"),scope,"请制作盘点周报。").getString("order")
    check(office.askUser(project,"turn","选哪一份？",listOf("甲","乙"),scope,"不要覆盖同轮来源。").getString("order")==chat)
    val chatQuestion=questions().getValue(chat)
    check(chatQuestion.getString("event")=="请制作盘点周报。" && chatQuestion.getString("sourceText")=="请制作盘点周报。")
    archive(chatQuestion)
    check(chat !in questions())
    val technical = submit()
    store.update(technical) { it.put("status","paused").put("error","retry").put("phase","执行中断") }
    check(technical !in questions() && !store.detail(technical).has("userQuestion"))
    val reminder = submit()
    store.update(reminder) {
        it.put("status","done").put("phase","已交付").put("summary","报销提醒没有设成。")
            .put("result","未设置当地时间（Asia/Shanghai）2020 年 11 月 24 日 20:00 的一次性提醒「请提交报销」。")
            .put("userQuestion","你想用哪个应用设置这条提醒？").put("questionSource","chief")
    }
    val followUp=questions().getValue(reminder)
    val reply=JSONObject().put("project",project).put("order",reminder).put("version",followUp.getString("version"))
        .put("decision","input").put("questionText",followUp.getString("text")).put("note","明天八点")
    check(runCatching {
        office.answerQuestion(reply.put("displayedDecision","旧显示问题")) { error("stale decision was sent") }
    }.exceptionOrNull()?.message=="问题已更新，请重新打开")
    office.answerQuestion(reply.put("displayedDecision",followUp.getString("decision")), "phone/test") { delivery ->
        check("新时间" in delivery.message && "原定时间已过" in delivery.message && "哪个应用" !in delivery.message && delivery.note=="明天八点")
        check(delivery == orders.pendingDeliveries().single { it.version == delivery.version })
    }
    check(reminder !in questions())
    office.answerQuestion(reply) { delivery ->
        check(delivery.binding == QuestionStore.AnswerBinding(project, scope, "phone/test"))
        orders.finishDelivery(delivery.version)
    }
    office.answerQuestion(reply) { error("Completed answer was dispatched twice") }
    val receiptsFile = File(binding, "question-receipts.sqlite3")
    val receiptOrders = com.mindtravel.reduction.app.desktophost.host.WorkOrders(receiptsFile)
    val order = "receipt-fixture"
    JdbcLedger(receiptsFile).transaction { sql ->
        sql.execute("INSERT INTO delivery_order VALUES(?,?,?,?,?,?,?,?)", order, project, "Receipt", "delivery", "check", "unknown", "open", "1")
    }
    val linked = submit()
    pause(linked,sample)
    store.update(linked) { it.put("orderId",order) }
    fun linkedQuestion() = WorkspaceQuestions(store,receiptOrders)
        .list(project,listOf(project to binding.path),includeSource=true).objects().single { it.getString("order") == order }
    val question = linkedQuestion()
    val source = question.getString("sourceVersion")
    val version = question.getString("version")
    check(source != version)
    receiptOrders.markAnswered(source, "old receipt", sample, sample)
    check(linkedQuestion().let { it.getString("version") == version && !it.getBoolean("answered") })
    receiptOrders.markAnswered(version, "current receipt", sample, sample)
    check(linkedQuestion().let { it.getString("version") == version && it.getBoolean("answered") })
    println("PASS real input survives technical wording, rebinds and incomplete continuations; delivered ancestry and archived versions leave the inbox")
}
