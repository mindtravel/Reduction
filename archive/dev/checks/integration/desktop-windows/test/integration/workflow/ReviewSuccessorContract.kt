package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceTicketProtocol
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.OrderReviews
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets

import com.mindtravel.reduction.plugin.harness.shared.QuestionPresentation

import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifyReviewSuccessor(temp: File) {
    verifySupersededPlanningAttempt(temp)
    verifyTextSynthesisSuccessor(temp)
    for (historical in listOf(false, true)) {
        val project = "project"
        val root = temp.canonicalPath
        val order = "order"
        val title = "review fixture"
        val folder = File(temp, "returned-order-$historical").apply { mkdirs() }
        val store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder)
        val policy="须含独立审核人的结论；未审核不计为验收通过。"
        val input = JSONObject().put("project", project).put("root", root).put("goal", title)
            .put("orderId", order).put("orderRevision", "frozen").put("sources", JSONArray()).put("topic", "unknown")
            .put("workOrder", JSONObject().put("title", title).put("acceptance",policy)).put("handoff", JSONObject().put("text", "original"))
        val intent = WorkspaceTicketProtocol.reviewedIntent(input)
        val id = store.submit(UUID.randomUUID().toString(), if (historical) "retired-identity" else intent, input)
        store.update(id) { t ->
            if (historical) { t.remove("protocol"); t.put("executor","retired"); t.put("toolCall",JSONObject().put("name","retired")) }
            t.put("status","done").put("summary","delivery").put("result","delivery").put("phase","已交付")
            if (!historical) t.put("summary","自动检查通过。独立人工审核尚待签署。").put("reviewSubject","R-04 质量门禁")
        }
        val original = store.detail(id)
        val revision = store.orderDelivery(project,root,order,title)!!.getString("revision")
        val review = JSONObject().put("ticket",id).put("revision",revision).put("decision","returned").put("note","revise")
        if (!historical) {
            val delivery=store.orderDelivery(project,root,order,title)!!
            val item=JSONObject().put("title",title).put("text","可以验收吗？")
            QuestionPresentation.review(item,delivery,original,policy)
            check(!item.getBoolean("reviewAvailable") && "R-04" !in item.getString("event") && "签署" in item.getString("decision"))
            check(!QuestionPresentation.independentReviewPending("新要求：$policy",delivery.getString("summary"),original))
            check(!QuestionPresentation.independentReviewPending(policy,"此前一度记录独立人工审核尚待签署。审核人现已签署。",original))
            val accept=JSONObject(review.toString()).put("decision","accepted").put("note","")
            check(runCatching { store.reviewOrder(project,root,order,title,accept,policy) }.exceptionOrNull()?.message=="请先补齐独立审核人的签署结论")
            check(!store.orderDelivery(project,root,order,title)!!.has("review"))
        }
        val answer = OrderReviews.Answer("question", JSONArray(listOf(project,order,"returned","revise")).toString(), "审核？", "审核？")
        val ledger = com.mindtravel.reduction.data.storage.JdbcLedger(File(folder, "tickets.sqlite3"))
        ledger.transaction { it.execute("CREATE TRIGGER block_review_receipt BEFORE INSERT ON order_review_answer BEGIN SELECT RAISE(ABORT,'receipt unavailable'); END") }
        check(runCatching { store.reviewOrder(project,root,order,title,review,answer=answer) }.isFailure)
        check(!store.orderDelivery(project,root,order,title)!!.has("review") && store.reviewAnswer("question") == null)
        ledger.transaction { it.execute("DROP TRIGGER block_review_receipt") }
        repeat(2) { store.reviewOrder(project,root,order,title,review,answer=answer) }
        check(com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder).reviewAnswer("question") == answer.value)
        val successor = requireNotNull(store.claim(project))
        WorkspaceTicketProtocol.requireCurrent(successor)
        check(!successor.has("executor") && !successor.has("toolCall") && successor.getString("revisionNote") == "revise")
        check(successor.getJSONArray("nodes").length() == 0 && successor.getInt("epoch") == 1)
        check(successor.getString("id") != id && store.detail(id).similar(original))
        // A normal intake with identical authority, inputs and order revision attaches to the queued successor.
        check(store.submit(UUID.randomUUID().toString(),intent,JSONObject(input.toString())) == successor.getString("id"))
        check(store.claim(project) == null)
    }
}

private fun verifySupersededPlanningAttempt(temp: File) {
    val project = "project"
    val root = temp.canonicalPath
    val order = "R-test"
    val title = "original whole-order title"
    val folder = File(temp,"superseded-planning").apply { mkdirs() }
    val store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder)
    val ledger = com.mindtravel.reduction.data.storage.JdbcLedger(File(folder,"tickets.sqlite3"))
    fun input(revision: String, goal: String = title) = JSONObject()
        .put("project", project).put("root", root).put("topic","unknown").put("goal", goal)
        .put("sources", JSONArray()).put("orderId", order).put("orderRevision", revision)
        .put("workOrder", JSONObject().put("title", title).put("deliverable","report").put("acceptance","signed source"))
    fun submit(body: JSONObject) = store.submit(UUID.randomUUID().toString(),UUID.randomUUID().toString(),body)
    fun pause(id: String) = store.update(id) { ticket ->
        ticket.put("status","paused").put("phase","执行中断").put("failedPhase","主管编排")
            .put("failureKind","network_retries_exhausted").put("error","synthetic network failure")
    }
    fun finish(id: String) = store.update(id) { ticket ->
        val item = JSONObject().put("kind","text").put("id","result").put("subject","report")
        val node = JSONObject().put("id","n1").put("title","report").put("task","deliver report").put("deps",JSONArray())
            .put("deliverables",JSONArray().put(item)).put("attempts",1).put("status","done").put("textDelivery","verified text")
        ticket.put("nodes",JSONArray().put(node))
        val progress = StaffDeliveries.assess(ticket,folder,JSONArray())
        check(progress.getJSONArray("fulfilled").length()==1)
        ticket.put("deliveryProgress",progress).put("status","done").put("phase","已交付")
            .put("summary","summary").put("result","verified whole-order report")
    }
    fun delivery() = requireNotNull(store.orderDelivery(project,root,order,title))
    fun reviewable() = store.orderDelivery(project,root,order,title)?.optBoolean("canReview") == true
    fun resumeAttempt(id: String) = store.update(id) { it.put("status","queued").remove("failureKind") }
    val parent = submit(input("old"))
    pause(parent)
    val successor = submit(input("updated evidence").put("parentTicket",parent))
    finish(successor)
    val revision=delivery().getString("revision")
    val accept=JSONObject().put("ticket",successor).put("revision",revision).put("decision","accepted").put("note","fixture")
    check(delivery().getBoolean("canReview"))
    val orders=com.mindtravel.reduction.app.desktophost.host.WorkOrders(File(folder,"orders.sqlite3"))
    fun displayedStatus(): String {
        val row=JSONObject().put("title",title).put("status","待开始")
        orders.applyProgress(row,store.summaries(project,root).objects())
        return row.getString("status")
    }
    check(displayedStatus()=="待验收")
    val original=store.detail(parent)
    check(original.getString("status")=="paused" && original.getString("supersededBy")==successor)
    check(store.summaries(project,root).objects().single { it.getString("id")==parent }.let {
        it.getString("supersededBy")==successor && !it.has("userQuestion")
    })
    check(runCatching { resumeAttempt(parent) }.isFailure && store.detail(parent).similar(original))

    // All unrelated unfinished executions, including another planning failure, still block review.
    val other=submit(input("different work","verify a separate part"))
    for (status in listOf("queued","running","paused")) {
        store.update(other) { it.put("status",status) }
        check(!delivery().getBoolean("canReview"))
        check(runCatching { store.reviewOrder(project,root,order,title,accept) }.isFailure)
    }
    store.update(other) { it.put("status","cancelled") }

    fun editBody(id: String, change: (JSONObject)->Unit) {
        ledger.transaction { sql ->
            val current=JSONObject(sql.rows("SELECT body FROM ticket WHERE id=?",id).single().single())
            change(current)
            sql.execute("UPDATE ticket SET body=? WHERE id=?",current.toString(),id)
        }
    }
    // A similar goal alone, an out-of-scope continuation, different acceptance, or a lost source is insufficient.
    for ((key,value) in listOf("parentTicket" to "other-parent","root" to "different-root","goal" to "partial goal")) {
        val saved=store.detail(successor).getString(key)
        editBody(successor) { it.put(key,value) }; check(!reviewable())
        editBody(successor) { it.put(key,saved) }
    }
    editBody(successor) { it.getJSONObject("workOrder").put("acceptance","different") };check(!delivery().getBoolean("canReview"))
    editBody(successor) { it.getJSONObject("workOrder").put("acceptance","signed source") }
    editBody(parent) { it.getJSONArray("sources").put(JSONObject().put("path","retained.txt").put("sha256","old")) }
    check(!delivery().getBoolean("canReview"));editBody(parent) { it.put("sources",JSONArray()) }
    editBody(parent) { it.getJSONObject("workOrder").put("evidence",JSONArray().put(JSONObject().put("note","required source"))) }
    check(!reviewable());editBody(parent) { it.getJSONObject("workOrder").remove("evidence") }
    editBody(parent) { it.put("deliveredCards",JSONObject().put("card",JSONObject())) }
    check(!delivery().getBoolean("canReview"));editBody(parent) { it.remove("deliveredCards") }
    editBody(parent) { it.put("failureKind","permission") };check(!delivery().getBoolean("canReview"))
    editBody(parent) { it.put("failureKind","network_retries_exhausted") }

    // A previous execution that actually tried a tool cannot be discarded as a planning failure.
    ledger.transaction { sql ->
        sql.execute("INSERT INTO workspace_call(id,operation,actor,ticket,node,epoch,attempt,name,fingerprint,slot,started,status,receipts,reserved) VALUES('call','op','staff',?,'n1',1,1,'card','test','',0,'started','[]',0)",parent)
    }
    check(!delivery().getBoolean("canReview"))
    ledger.transaction { sql -> sql.execute("DELETE FROM workspace_call WHERE id='call'") }


    val successorBody=store.detail(successor)
    editBody(successor) { it.getJSONArray("nodes").getJSONObject(0).put("textDelivery","changed actual evidence") }
    check(!delivery().getBoolean("canReview"));editBody(successor) { it.put("nodes",successorBody.getJSONArray("nodes")) }
    ledger.transaction { sql -> sql.execute("UPDATE chief_report SET markdown=markdown || '!' WHERE ticket=? AND revision=?",successor,revision) }
    check(!delivery().getBoolean("canReview"))
    ledger.transaction { sql -> sql.execute("UPDATE chief_report SET markdown=substr(markdown,1,length(markdown)-1) WHERE ticket=? AND revision=?",successor,revision) }

    check(delivery().getBoolean("canReview"))
    val concurrent=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder)
    val start=java.util.concurrent.CountDownLatch(1)
    val staleResume=java.util.concurrent.CompletableFuture.supplyAsync {
        start.await()
        runCatching { concurrent.update(parent) { it.put("status","queued").remove("failureKind") } }.isFailure
    }
    start.countDown()
    repeat(2) { store.reviewOrder(project,root,order,title,accept) }
    check(staleResume.get(10,java.util.concurrent.TimeUnit.SECONDS) && displayedStatus()=="已验收")
    check(!delivery().getBoolean("canReview") && delivery().getJSONObject("review").getString("decision")=="accepted")
    check(store.detail(parent).getString("status")=="paused" && store.claim(project)==null)
    // A lost artifact after acceptance cannot reopen the earlier attempt.
    editBody(successor) { it.remove("deliveryProgress") }
    check(runCatching { resumeAttempt(parent) }.isFailure && store.claim(project)==null)
    println("PASS complete explicit successor clears only its untouched planning predecessor; scoped review, verified evidence and stale-resume fence")
}

/** A failed report synthesis can follow completed, verified read-only research. */
private fun verifyTextSynthesisSuccessor(temp: File) {
    val folder = File(temp,"text-synthesis").apply { mkdirs() }
    val store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder)
    val db = com.mindtravel.reduction.data.storage.JdbcLedger(File(folder,"tickets.sqlite3"))
    val project = "demo"
    val root = temp.canonicalPath
    val order = "order"
    val title = "whole technical report"
    fun submit(revision: String, parent: String? = null) = store.submit(UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),JSONObject().put("project",project).put("root",root).put("goal",title)
            .put("topic","unknown").put("sources",JSONArray()).put("orderRevision",revision).put("orderId",order)
            .put("parentTicket",parent).put("workOrder",JSONObject().put("title",title)
                .put("deliverable","research report").put("acceptance","preserve exact references")))
    fun files(id: String) = File(folder,"work/" + StaffDeliveries.digest(project.toByteArray()).take(20) + "/" + id)
    fun textFile(id: String) = File(files(id),"node-1/result.md")
    fun finish(id: String, paused: Boolean) {
        val bytes = if (paused) "first verified note" else "updated and complete research"
        val file = textFile(id)
        check(file.parentFile.mkdirs());file.writeText(bytes)
        store.update(id) { t ->
            val item = JSONObject().put("id","result").put("kind","text").put("subject","whole report")
            val node = JSONObject().put("id","n1").put("actor","chief").put("title","research").put("task","check sources")
                .put("attempts",1).put("status","done").put("stopReason","returned").put("deps",JSONArray())
                .put("deliverables",JSONArray().put(item)).put("artifact","node-1/result.md").put("output",bytes).put("textDelivery",bytes)
            t.put("nodes",JSONArray().put(node)).put("phase","主管汇总")
            t.put("deliveryProgress",StaffDeliveries.assess(t,files(id),JSONArray()))
            if (paused) t.put("status","paused").put("failedPhase","主管汇总").put("phase","执行中断")
                .put("failureKind","network_retries_exhausted").put("error","synthetic network failure")
            else t.put("status","done").put("phase","已交付").put("artifactDir",files(id).absolutePath).put("result",bytes)
        }
    }
    fun call(id: String, owner: String, tool: String, state: String, receipts: JSONArray, reserved: Int = 0) {
        db.transaction { sql ->
            sql.execute("INSERT INTO workspace_call(id,operation,actor,ticket,node,epoch,attempt,name,fingerprint,slot,started,ended,status,error,receipts,reserved) " +
                "VALUES(?,?,'chief',?,'n1',1,1,?,'input','',1,2,?,?,?,?)",
                id,id,owner,tool,state,if(state=="failed") "invalid_arguments" else "",receipts.toString(),reserved.toString())
        }
    }
    fun eraseCall(id: String) { db.transaction { it.execute("DELETE FROM workspace_call WHERE id=?",id) } }
    fun updateRaw(id: String, change: (JSONObject)->Unit) {
        db.transaction { sql ->
            val t=JSONObject(sql.rows("SELECT body FROM ticket WHERE id=?",id).single().single())
            change(t);sql.execute("UPDATE ticket SET body=? WHERE id=?",t.toString(),id)
        }
    }
    val parent=submit("old")
    finish(parent,true)
    val hash=StaffDeliveries.digest("source".toByteArray())
    val source=JSONObject().put("kind","source").put("ref","workspace/source/version/$hash/test.txt").put("revision",hash)
    call("read",parent,"read_workspace","ok",JSONArray().put(source))
    call("bad-offset",parent,"read","failed",JSONArray())
    val successor=submit("new",parent)
    finish(successor,false)
    val review={ requireNotNull(store.orderDelivery(project,root,order,title)) }
    val canReview={ review().getBoolean("canReview") }
    check(canReview())
    check(store.detail(parent).getString("supersededBy")==successor)
    check(runCatching { store.update(parent) { it.put("status","queued").remove("failureKind") } }.isFailure)

    for (id in listOf(parent,successor)) {
        val file=textFile(id);val saved=file.readBytes()
        file.writeText("changed content");check(!canReview());file.writeBytes(saved)
        val original=store.detail(id)
        updateRaw(id) { it.getJSONObject("deliveryProgress").getJSONArray("fulfilled").getJSONObject(0)
            .getJSONObject("receipt").put("revision","0".repeat(64)) }
        check(!canReview());updateRaw(id) { it.put("deliveryProgress",original.getJSONObject("deliveryProgress")) }
        call("write",id,"card","ok",JSONArray());check(!canReview());eraseCall("write")
        call("open",id,"read_workspace","started",JSONArray());check(!canReview());eraseCall("open")
        call("reserved",id,"read_workspace","ok",JSONArray(),1);check(!canReview());eraseCall("reserved")
        val other=JSONObject(source.toString()).put("kind","card")
        call("mixed",id,"read_workspace","ok",JSONArray().put(other));check(!canReview());eraseCall("mixed")
        val marked=JSONObject(source.toString()).put("revision","0".repeat(64))
        call("bad-hash",id,"read_workspace","ok",JSONArray().put(marked));check(!canReview());eraseCall("bad-hash")
        updateRaw(id) { it.put("proposalBatch","pending-approval") };check(!canReview());updateRaw(id) { it.remove("proposalBatch") }
        updateRaw(id) { it.getJSONArray("nodes").getJSONObject(0).put("artifact","../other/result.md") }
        check(!canReview());updateRaw(id) { it.put("nodes",original.getJSONArray("nodes")) }
    }
    val reportRevision=review().getString("revision")
    db.transaction { it.execute("UPDATE chief_report SET markdown=markdown || '!' WHERE ticket=?",parent) }
    check(!canReview())
    db.transaction { it.execute("UPDATE chief_report SET markdown=substr(markdown,1,length(markdown)-1) WHERE ticket=?",parent) }
    updateRaw(parent) { it.put("failedPhase","主管编排") };check(!canReview())
    updateRaw(parent) { it.put("failedPhase","主管汇总") }
    check(canReview())
    val unrelated=submit("independent")
    check(!canReview());store.update(unrelated) { it.put("status","cancelled") }
    val second=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder)
    val start=java.util.concurrent.CountDownLatch(1)
    val racing=java.util.concurrent.CompletableFuture.supplyAsync {
        start.await();runCatching { second.update(parent) { it.put("status","queued") } }.isFailure
    }
    start.countDown()
    store.reviewOrder(project,root,order,title,JSONObject().put("ticket",successor).put("revision",reportRevision)
        .put("decision","accepted").put("note","synthetic review"))
    check(racing.get(10,java.util.concurrent.TimeUnit.SECONDS))
    check(review().getJSONObject("review").getString("decision")=="accepted")
    check(store.detail(parent).getString("status")=="paused" && store.claim(project)==null)
    println("PASS read-only report synthesis failure covered only by a verified whole-order continuation; altered texts, writes and stale resume rejected")
}
