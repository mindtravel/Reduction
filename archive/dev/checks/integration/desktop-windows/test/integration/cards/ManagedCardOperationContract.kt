package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.runtime.api.card.ManagedCardRequest
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.managed

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceCallAudit
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.CallDisposition
import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Exercise host schema, real workspace grants, per-node audit, durable mutations and deliverable matching. */
internal fun verifyManagedCardOperations(temp: File) {
    verifyCardActionPlanIdentity(temp)
    verifyWorkspaceCardCommits(temp)
    val root = File(temp,"managed-card-protocol").apply { mkdirs() }
    val cards = testCards(File(root,"cards"))
    val old = "原始/样本"
    val moved = "归档/新名"
    val cardId = cards.create(old,"<html><body><p>证据</p><p>第二段</p></body></html>").value
    val layout = "原始/段落排序测试"
    cards.create(layout,"<!doctype html><html><body><p>第一段</p><p>第二段</p></body></html>")
    val cfg = AppSettings(opencodeEnabled=true,agentDirectories=listOf(
        com.mindtravel.reduction.runtime.permissions.AgentDirectory(root.path,false,projectId="personal")))
    var grant = WorkspaceGrant(card=setOf("read","edit","deliver"),cardNames=setOf(old,moved,layout))
    val policy = WorkspaceCardPolicy(DesktopRuntime.company, "personal",root,{cfg},CardSources(File(root,"mounts")),emptyList()) { grant }
    val catalog = WorkspaceTools({ grant }) {}
    val db = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(File(root,"office").apply { mkdirs() })
    val ticket = db.submit(UUID.randomUUID().toString(),"managed-card-test",
        JSONObject().put("project","personal").put("root",root.path).put("goal","托管操作").put("sources",JSONArray()))
    val epoch = requireNotNull(db.claim("personal")).getInt("epoch")
    val audit = WorkspaceCallAudit(db,ticket,epoch,catalog::authorize,catalog::effect)
    val edit = CardTool(cards,CardFiles(DesktopRuntime.company, cards,File(root,"exports")),cfg,libraryRoot=root)
    val managed = edit.managed(policy)
    managed.register(catalog,{ edit },audit::lifecycleOperationId,{id, snapshot ->
        db.update(ticket) { t ->
            CardDeliveries.record(root,t,id,snapshot)
            if (snapshot!=null) audit.stamp(t.getJSONObject("deliveredCards").getJSONObject(id))
        }
    },{_,_->})
    fun objective(kind: String, subject: String, action: String? = null, to: String? = null) =
        JSONObject().put("kind",kind).put("subject",subject).put("action",action).put("to",to)
    val targets = JSONArray().put(objective("card_action",old,"card.move",moved))
        .put(objective("card_action",moved,"card.delete"))
        .put(objective("card_action",moved,"card.restore",old))
        .put(objective("card",old,"card.deliver"))
    val node = JSONObject().put("id","n1").put("actor","chief").put("status","running")
        .put("attempts",1).put("deliverables",targets)
    StaffDeliveries.requirements(node)
    targets.objects().forEach { StaffDeliveries.authorizePlan(it,policy,managed) }
    db.update(ticket) { it.put("nodes",JSONArray().put(node)) }
    audit.begin(node,WorkspaceActor.CHIEF)
    val registry=ToolRegistry(catalog.tools,declaration={ it },observe=audit::callWithContext)
    fun args(card:String?, op:JSONObject) = JSONObject().put("card",card).put("do",op)
    fun call(args: JSONObject) = registry.executeWithOutcome("card",args.toString())
    fun read(name: String): JSONObject = JSONObject(call(JSONObject().put("card",name)).text)
    fun assessment(calls: JSONArray = db.calls(ticket)) = StaffDeliveries.assess(db.detail(ticket),root,calls)
    fun fulfilled() = assessment().getJSONArray("fulfilled").length()
    val blocks = JSONObject(call(args(layout,JSONObject().put("blocks",true))).text).getJSONArray("blocks")
    val first = blocks.getJSONObject(0).getString("ref")
    val second = blocks.getJSONObject(1).getString("ref")
    val reordered = call(args(layout,JSONObject().put("action","block.move").put("ref",second).put("at",JSONObject().put("before",first))))
    check(reordered.status == ToolExecution.Status.SUCCEEDED && reordered.receipts.none { it.kind == "card_action" })
    val body = read(layout).getString("source")
    check(body.indexOf("第二段") < body.indexOf("第一段") && fulfilled() == 0)
    val snapshot = read(cardId)
    check(snapshot.getString("name")==old && snapshot.getString("id")==cardId)
    val revision = snapshot.getString("lifecycleRevision")
    check(revision.length==64)
    fun move(to: String, rev: String = revision) =
        args(old,JSONObject().put("action","card.move").put("to",to).put("revision",rev))

    check(call(move("别区/不准")).errorCode=="permission" && cards.pathOf(cardId)==old)
    check(call(move(moved,"0".repeat(64))).errorCode=="version_conflict")
    val planned = move(moved)
    val operation = audit.lifecycleOperationId(planned)
    val reserved = db.startCall("lost-reply",ticket,"n1",epoch,1,WorkspaceActor.CHIEF,"card",
        StaffDeliveries.digest(StaffDeliveries.canonical(planned).toByteArray()),"item-1",operation,true)
    check(reserved == CallDisposition.EXECUTE)
    // The storage receipt has committed; the first process never wrote a successful tool return.
    val request = requireNotNull(ManagedCardRequest.parse(planned,planned.getJSONObject("do")))
    managed.execute(request,operation)
    check(cards.pathOf(cardId)==moved && fulfilled()==0)
    val done = call(planned)
    check(done.status == ToolExecution.Status.SUCCEEDED && done.receipts.single().cardAction?.record?.operationId==operation)
    check(fulfilled()==1 && JSONObject(call(planned).text).getString("operationId")==operation)
    val sameViaId = args(cardId,JSONObject(planned.getJSONObject("do").toString()).put("from",old))
    check(JSONObject(call(sameViaId).text).getString("operationId") == operation && fulfilled()==1)

    val trashCall = args(cardId,JSONObject().put("action","card.delete").put("revision",read(cardId).getString("lifecycleRevision")))
    val deleted = JSONObject(call(trashCall).text)
    val trash = deleted.getString("trashId")
    check(deleted.getString("cardId")==cardId && cards.resolve(cardId)==null)
    check(JSONObject(call(trashCall).text).getString("trashId")==trash && fulfilled()==2)
    // Another workspace shares the library but has no edit grant for the card in the trash.
    val otherRoot = File(root,"other-workspace").apply { mkdir() }
    val otherCfg = cfg.copy(agentDirectories=listOf(com.mindtravel.reduction.runtime.permissions.AgentDirectory(otherRoot.path,false,projectId="other")))
    val missing = UUID.randomUUID().toString()
    fun rejection(action: () -> Unit): Pair<String, String?> {
        val failure = runCatching(action).exceptionOrNull()
        check(failure is ToolProblem)
        return failure.code to failure.message
    }
    for ((otherGrant,code) in listOf(WorkspaceGrant() to "permission",
        grant.copy(card=setOf("read","deliver")) to "permission",
        grant.copy(cardNames=setOf(old)) to "permission")) {
        val otherPolicy = WorkspaceCardPolicy(DesktopRuntime.company, "other",otherRoot,{otherCfg},CardSources(File(otherRoot,"mounts")),emptyList()) { otherGrant }
        val other = edit.managed(otherPolicy)
        fun planError(id: String) = rejection {
            StaffDeliveries.authorizePlan(objective("card_action",old,"card.restore",old).put("trashId",id),otherPolicy,other)
        }
        fun restoreError(id: String) = rejection {
            val op = JSONObject().put("action","card.restore").put("trashId",id).put("to",old)
            other.execute(requireNotNull(ManagedCardRequest.parse(args(null,op),op)),UUID.randomUUID().toString())
        }
        val plan = planError(missing)
        val execution = restoreError(missing)
        check(plan.first == code && planError(trash) == plan)
        check(execution.first == code && restoreError(trash) == execution)
    }
    val restore = args(null,JSONObject().put("action","card.restore").put("trashId",trash).put("to",old))
    val restoreByTrash = objective("card_action",trash,"card.restore",old).put("trashId",trash)
    StaffDeliveries.authorizePlan(restoreByTrash,policy,managed)
    check(restoreByTrash.getString("subject")==moved)
    val restored = JSONObject(call(restore).text)
    check(restored.getString("cardId")==cardId && cards.pathOf(cardId)==old && fulfilled()==3)
    StaffDeliveries.authorizePlan(restoreByTrash,policy) // A resumed, already-normalized plan can reconcile a consumed trash entry.
    val newPlan = objective("card_action",trash,"card.restore",old).put("trashId",trash)
    val missingTrash = runCatching { StaffDeliveries.authorizePlan(newPlan,policy,managed) }.exceptionOrNull()
    check(missingTrash is ToolProblem && missingTrash.code == "trash_not_found")
    check(JSONObject(call(restore).text).getString("operationId")==restored.getString("operationId") && fulfilled()==3)
    check(assessment().getJSONArray("missing").getJSONObject(0).getString("kind")=="card")
    val calls = db.calls(ticket)
    calls.objects().forEach { it.put("tool","bash") }
    check(assessment(calls).getJSONArray("fulfilled").length()==0)
    check(call(args(cardId,JSONObject().put("deliver",true))).status==ToolExecution.Status.SUCCEEDED)
    check(fulfilled()==4)
    grant=grant.copy(card=setOf("read","deliver"))
    StaffDeliveries.authorizePlan(objective("text","调研"),policy,managed)
    StaffDeliveries.authorizePlan(objective("card",old,"card.deliver"),policy,managed)
    val denied = runCatching { StaffDeliveries.authorizePlan(objective("card",old,"card.write"),policy,managed) }.exceptionOrNull()
    check(denied is ToolProblem && denied.code == "permission" && denied.message.orEmpty().contains("有相应授权的工作区"))
    check(call(restore).errorCode=="permission")
}

private fun verifyCardActionPlanIdentity(temp: File) {
    val root = File(temp, "card-action-plan-identity").apply { mkdirs() }
    val cards = testCards(File(root, "cards"))
    val settings = AppSettings(agentDirectories = listOf(
        com.mindtravel.reduction.runtime.permissions.AgentDirectory(root.path, false, projectId = "personal")))
    val grant = WorkspaceGrant(card = setOf("read", "edit", "deliver"), usePersonalCards = true)
    val policy = WorkspaceCardPolicy(DesktopRuntime.company, "personal", root, { settings }, CardSources(File(root, "mounts")), emptyList()) { grant }
    val tool = CardTool(cards, CardFiles(DesktopRuntime.company, cards, File(root, "exports")), settings, libraryRoot = root)
    val managed = tool.managed(policy)
    fun execute(id: String, action: String, to: String? = null, trashId: String? = null): JSONObject {
        val operation = JSONObject().put("action", action).put("to", to).put("trashId", trashId)
        if (action != "card.restore") {
            val source = JSONObject(tool.execute(JSONObject().put("card", id).toString()))
            operation.put("revision", source.getString("lifecycleRevision"))
        }
        val args = JSONObject().put("card", id).put("do", operation)
        val request = requireNotNull(ManagedCardRequest.parse(args, operation))
        return managed.execute(request, StaffDeliveries.digest(UUID.randomUUID().toString().toByteArray())).receipts.single().json()
    }
    fun fulfilled(plan: JSONObject, receipt: JSONObject, labelled: Boolean): Int {
        val ticket = JSONObject().put("id", "identity-check").put("nodes", JSONArray().put(
            JSONObject().put("id", "n1").put("deliverables", JSONArray().put(plan))))
        val call = JSONObject().put("callId", "identity-call").put("node", "n1").put("tool", "card").put("status", "ok")
            .put("slot", if (labelled) "selected" else "").put("operationId", receipt.getString("revision"))
            .put("receipts", JSONArray().put(receipt))
        return StaffDeliveries.assess(ticket, root, JSONArray().put(call)).getJSONArray("fulfilled").length()
    }
    for (action in listOf("card.move", "card.delete", "card.restore")) {
        val suffix = action.substringAfter('.')
        val path = "同名/$suffix"
        val selected = cards.create(path, "selected $suffix").value
        val namesake = cards.create(path, "namesake $suffix").value
        val destination = if (action == "card.move") "归档/$suffix" else if (action == "card.restore") path else null
        val plan = JSONObject().put("id", "selected").put("kind", "card_action").put("subject", selected)
            .put("action", action).put("to", destination)
        StaffDeliveries.authorizePlan(plan, policy, managed)
        check(plan.getString("subject") == path && plan.getString("subjectCardId") == selected)
        val selectedTrash = if (action == "card.restore") execute(selected, "card.delete").getJSONObject("operation").getString("trashId") else null
        val namesakeTrash = if (action == "card.restore") execute(namesake, "card.delete").getJSONObject("operation").getString("trashId") else null
        if (selectedTrash != null) {
            val restorePlan = JSONObject(plan.toString()).put("subject", selectedTrash).put("trashId", selectedTrash)
            StaffDeliveries.authorizePlan(restorePlan, policy, managed)
            check(restorePlan.getString("subjectCardId") == selected)
            val wrongSelection = JSONObject(restorePlan.toString()).put("subjectCardId", namesake)
            check(runCatching { StaffDeliveries.authorizePlan(wrongSelection, policy, managed) }.isFailure)
        }
        val wrong = execute(namesake, action, destination, namesakeTrash)
        for (labelled in listOf(false, true)) check(fulfilled(plan, wrong, labelled) == 0) { "Wrong card ID fulfilled $action" }
        val legacy = JSONObject(plan.toString()).apply { remove("subjectCardId") }
        check(fulfilled(legacy, wrong, true) == 1) { "Legacy unbound action receipt no longer matches" }
        if (destination != null) check(cards.rename(namesake, "别处/$suffix"))
        val correct = execute(selected, action, destination, selectedTrash)
        for (labelled in listOf(false, true)) check(fulfilled(plan, correct, labelled) == 1)
    }
    println("PASS selected card IDs bind move/delete/restore plans; namesake receipts cannot fulfill them and legacy unbound plans remain readable")
}
