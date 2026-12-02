package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyReusedCardProofs
import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.managed

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceCallAudit
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import com.mindtravel.reduction.runtime.loading.tool.proof
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.*
import java.io.File
import java.util.UUID

internal fun verifyStaffDeliveries(temp:File) {
    verifyWorkspaceArtifacts(temp)
    verifyReusedCardProofs(temp)
    val folder = File(temp,"staff-proof").apply { mkdirs() }
    val db = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder)
    val id = db.submit(UUID.randomUUID().toString(),"proof-fixture",JSONObject().put("project","personal").put("goal","proof").put("root","fixture").put("sources",JSONArray()))
    check(db.claim("personal")?.getInt("epoch") == 1)
    var authorized = true
    val authorize: (String, JSONObject) -> Unit = { _,args ->
        if (!authorized) throw ToolProblem("permission","授权已撤销")
        if (args.has("missingPath")) throw java.nio.file.NoSuchFileException("redacted-fixture")
    }
    fun describeFixture(name: String, arguments: JSONObject) = when (name) {
        "card" -> WorkspaceToolEffect.card(arguments)
        else -> WorkspaceToolEffect.REPEATABLE
    }
    val audit = WorkspaceCallAudit(db,id,1,authorize,::describeFixture)
    fun activate(audit: WorkspaceCallAudit, node: JSONObject, actor: WorkspaceActor) {
        node.put("actor",actor.value).put("status","running")
        db.update(id) { it.put("nodes",JSONArray().put(node)) }
        audit.begin(node,actor)
    }
    val items = StaffDeliveries.single("a","card","a").put(JSONObject().put("id","b").put("kind","card").put("subject","b"))
    val node = JSONObject().put("id","worker").put("attempts",1).put("deliverables",items).put("output","两张都完成")
    activate(audit,node,WorkspaceActor.STAFF)
    fun write(slot:String) = audit.call("card",JSONObject().put("deliverable",slot).put("do",JSONObject().put("deliver",true)).toString()) {
        db.update(id) { ticket ->
            CardDeliveries.record(folder,ticket,"card-1",CardSnapshot("一张卡","这是同一份正文","card-1","",emptyList()) { error("无附件") })
            audit.stamp(ticket.getJSONObject("deliveredCards").getJSONObject("card-1"))
        }
        ToolExecution("ok")
    }
    check(StaffDeliveries.assess(db.detail(id),folder,db.calls(id)).getJSONArray("fulfilled").length()==0)
    write("a"); write("b")
    check(StaffDeliveries.assess(db.detail(id),folder,db.calls(id)).getJSONArray("fulfilled").length()==1)
    File(folder,"cards").listFiles()!!.single().writeText("corrupt fixture")
    check(StaffDeliveries.assess(db.detail(id),folder,db.calls(id)).getJSONArray("fulfilled").length()==0)
    val intended = "多 Agent 与多项目/04 状态图怎样恢复中断的工作"
    val reference = "Reduction/任务验收/424 在途任务跨重启"
    val namedNode = JSONObject().put("id","reader").put("attempts",1)
        .put("deliverables",JSONArray().put(JSONObject().put("kind","card").put("subject",intended)))
    val planned = StaffDeliveries.requirements(namedNode).getJSONObject(0)
    check(planned.has("id"))
    activate(audit,namedNode,WorkspaceActor.CHIEF)
    fun snapshot(title:String) {
        val args = JSONObject().put("card",title).put("do",JSONObject().put("deliver",true))
        audit.call("card",args.toString()) {
            db.update(id) { research ->
                CardDeliveries.record(folder,research,"id-" + title,CardSnapshot(title,"正文 " + title,"id-" + title,"",emptyList()) { error("无附件") })
                audit.stamp(research.getJSONObject("deliveredCards").getJSONObject("id-" + title))
            }
            ToolExecution("ok")
        }
    }
    snapshot(reference)
    check(StaffDeliveries.assess(db.detail(id),folder,db.calls(id)).getJSONArray("fulfilled").length() == 0)
    snapshot(intended)
    check(StaffDeliveries.assess(db.detail(id),folder,JSONArray()).getJSONArray("fulfilled").length() == 0)
    val proof = StaffDeliveries.assess(db.detail(id),folder,db.calls(id)).getJSONArray("fulfilled").getJSONObject(0)
    check(proof.getJSONObject("receipt").getString("ref") == "id-" + intended)
    fun fail() = audit.call("calculator","{\"expression\":\"redacted-fixture\"}") {
        ToolExecution("failed",status=ToolExecution.Status.FAILED,errorCode="invalid_arguments")
    }
    fail(); fail()
    check(!audit.needsSupervision)
    audit.call("github_repository","{}") { ToolExecution("fixture",receipts=listOf(ToolReceipt("source","https://github.com/example/project","abc"))) }
    fail(); check(!audit.needsSupervision); fail(); fail(); check(audit.needsSupervision)
    check(audit.supervisionEvidence().length() == 3)
    audit.acknowledgeSupervision()
    check(!audit.needsSupervision)
    // A process can stop after the table was saved, before the call receipt is recorded.
    val cards = testCards(File(temp, "replay-cards"))
    val settings = AppSettings(opencodeEnabled=true, agentDirectories=listOf(AgentDirectory(folder.path,false,projectId="personal")))
    val cardTool = CardTool(cards, CardFiles(DesktopRuntime.company, cards, File(temp, "exports")), settings, libraryRoot=temp)
    val grantsFile = File(folder,"workspaces.json")
    fun grantCard(enabled: Boolean) {
        val grant = JSONObject().put("card",JSONArray(listOf("read","deliver","edit")))
        if (!enabled) grant.put("denyTools",JSONArray(listOf("card")))
        grantsFile.writeText(JSONObject().put("personal",grant).toString())
    }
    grantCard(true)
    fun currentGrant() = WorkspaceGrant.parse(JSONObject(grantsFile.readText()))["personal"] ?: WorkspaceGrant()
    val workspace = WorkspaceTools(::currentGrant, {})
    val cardPolicy = WorkspaceCardPolicy(DesktopRuntime.company, "personal",folder,{ settings },CardSources(File(folder,"mounts.json")),emptyList(),::currentGrant)
    fun replayEffect(name: String, args: JSONObject) =
        if (name == "card") workspace.effect(name,args) else describeFixture(name,args)
    val rows = JSONObject().put("rows", JSONArray().put(JSONArray().put("One row").put(1)))
    val cardName = "QA/Replay"
    val raw = JSONObject().put("card",cardName).put("do",rows)
    check(cards.save(cardName, "<html><body><p>Original</p></body></html>"))
    val tableAudit = WorkspaceCallAudit(db,id,1,authorize,::replayEffect)
    cardTool.managed(cardPolicy).register(workspace,{ cardTool },tableAudit::lifecycleOperationId,
        { _,_ -> },{ _,_ -> },tableAudit::requireRunningCall)
    val tableNode = JSONObject().put("id","table-node").put("attempts",1)
    activate(tableAudit,tableNode,WorkspaceActor.STAFF)
    val quoted = JSONObject(raw.toString()).put("do", rows.toString())
    val interrupted = IllegalStateException("receipt interrupted")
    val lost = runCatching {
        tableAudit.call("card", quoted.toString()) { arguments ->
            cardTool.execute(arguments)
            throw interrupted
        }
    }
    check(lost.exceptionOrNull() === interrupted)
    repeat(2) { attempt ->
        activate(tableAudit,tableNode.put("attempts",attempt+2),WorkspaceActor.CHIEF)
        val blocked = tableAudit.call("card", raw.toString()) { error("repeated a committed table append") }
        check(blocked.errorCode == "reconcile_write")
        val read = tableAudit.call("card", JSONObject().put("card",cardName).toString()) {
            ToolExecution(cardTool.execute(it))
        }
        val document = JSONObject(read.text).getString("source")
        check(org.jsoup.Jsoup.parse(document).select("table").size == 1)
    }
    val commitNode = JSONObject().put("id","commit-node").put("attempts",1)
    val recovery = WorkspaceCallAudit(db,id,1,authorize,::replayEffect)
    activate(tableAudit,commitNode,WorkspaceActor.CHIEF)
    recovery.begin(commitNode,WorkspaceActor.STAFF)
    check(runCatching { recovery.call("card",raw.toString()) { error("wrong actor entered tool") } }
        .exceptionOrNull()?.message == "工作项的执行者或尝试次数已变化")
    recovery.begin(commitNode,WorkspaceActor.CHIEF)
    // Both actors race for the same operation. After the snapshot commits, the reply is lost.
    val lostReply = runCatching {
        tableAudit.call("card",raw.toString()) { arguments ->
            val competing = recovery.call("card",raw.toString()) { error("concurrent write") }
            check(competing.errorCode == "reconcile_write")
            cardTool.execute(arguments) { previous, card ->
                db.update(id) { t ->
                    CardDeliveries.record(folder,t,previous,card)
                    tableAudit.stamp(t.getJSONObject("deliveredCards").getJSONObject(cards.idOf(cardName).value))
                }
            }
            error("reply lost after stamped snapshot")
        }
    }
    check(lostReply.exceptionOrNull()?.message == "reply lost after stamped snapshot")
    activate(recovery,commitNode.put("attempts",2),WorkspaceActor.STAFF)
    val replay = recovery.call("card",quoted.toString()) { error("side effect repeated after committed snapshot") }
    check(replay.status == ToolExecution.Status.SUCCEEDED)
    val committed = db.calls(id).objects().filter { it.getString("node") == "commit-node" }
    check(committed.map { it.getString("operationId") }.distinct().size == 1)
    check(committed.map { it.getString("callId") }.distinct().size == 3)
    check(committed.map { it.getString("actor") } == listOf("chief","chief","staff"))

    authorized = false
    val revoked = recovery.call("card",quoted.toString()) { error("revoked operation executed") }
    check(revoked.errorCode == "permission")
    check(db.calls(id).objects().last().getString("errorCode") == "permission")
    authorized = true
    val missingPath = recovery.call("card",JSONObject().put("missingPath",true).toString()) { error("unresolved path executed") }
    check(missingPath.errorCode == "not_found" && "redacted-fixture" !in missingPath.text)

    // Change the real policy file inside the tool call, after its document write and before returning private content.
    workspace.register(ToolSpec("declared_effect", "fixture", emptyList()), "builtin", { true }, effect = {
        if (it.optBoolean("read")) WorkspaceToolEffect.REPEATABLE else WorkspaceToolEffect.UNKNOWN
    }) { error("Receipt fixture executes separately") }
    workspace.register(ToolSpec("unknown_effect", "fixture", emptyList()), "builtin", { true }) {
        error("Receipt fixture executes separately")
    }
    val privateAudit = WorkspaceCallAudit(db,id,1,workspace::authorize,workspace::effect)
    activate(privateAudit,JSONObject().put("id","replay-effect").put("attempts",1),WorkspaceActor.STAFF)
    fun interrupt(name: String, args: String) {
        check(runCatching {
            privateAudit.call(name,args) { error("Interrupted after dispatch") }
        }.exceptionOrNull()?.message == "Interrupted after dispatch")
    }
    val lookup = """{"read":true}"""
    interrupt("declared_effect",lookup)
    interrupt("declared_effect","{}")
    interrupt("unknown_effect","{}")
    check(privateAudit.call("declared_effect",lookup) { ToolExecution("Read again") }.text == "Read again")
    for (name in listOf("declared_effect","unknown_effect")) {
        check(privateAudit.call(name,"{}") { error("Unconfirmed effect executed twice") }.errorCode == "reconcile_write")
    }
    val privateNode = JSONObject().put("id","in-flight").put("attempts",1)
        .put("deliverables",StaffDeliveries.single("card","card",cardName))
    activate(privateAudit,privateNode,WorkspaceActor.CHIEF)
    grantCard(false)
    check(privateAudit.call("card",raw.toString()) { error("initially denied write executed") }.errorCode == "permission")
    grantCard(true)
    val withheld = runCatching {
        privateAudit.call("card",raw.toString()) { arguments ->
            cardTool.execute(arguments) { previous,snapshot ->
                db.update(id) { ticket ->
                    CardDeliveries.record(folder,ticket,previous,snapshot)
                    privateAudit.stamp(ticket.getJSONObject("deliveredCards").getJSONObject(cards.idOf(cardName).value))
                }
            }
            grantCard(false)
            ToolExecution("private-in-flight-result",receipts=listOf(ToolReceipt("source","private-in-flight-ref","fixed")))
        }
    }
    check(withheld.exceptionOrNull() is java.util.concurrent.CancellationException)
    val restricted = db.detail(id)
    check(restricted.getInt("epoch") == 1)
    val privateRows = db.calls(id)
    check(privateRows.objects().last().getString("status") == "withheld_ok" && "private-in-flight-ref" !in privateRows.toString())
    val snapshot = restricted.getJSONObject("deliveredCards").getJSONObject(cards.idOf(cardName).value)
    val readArgs = JSONObject().put("deliveryCard",cards.idOf(cardName).value).put("cardPage",0).put("revision",snapshot.getString("sha256"))
    check(File(File(folder,"cards"),snapshot.getString("sha256")).isFile)
    check(CardDeliveries.list(restricted).objects().none { it.getString("title") == cardName })
    check(runCatching { CardDeliveries.page(folder,restricted,readArgs) }.isFailure)
    check(StaffDeliveries.assess(restricted,folder,privateRows).getJSONArray("fulfilled").length() == 0)
    grantCard(true)
    check(privateAudit.call("card",raw.toString()) { error("committed private write repeated") }.status == ToolExecution.Status.SUCCEEDED)
    val released = db.detail(id)
    check(CardDeliveries.page(folder,released,readArgs).getString("document").isNotEmpty())
    check(StaffDeliveries.assess(released,folder,db.calls(id)).getJSONArray("fulfilled").length() == 1)

    val previewNode = JSONObject().put("id","preview-node").put("attempts",1).put("deliverables",StaffDeliveries.single("one","preview","card"))
    val preview = db.update(id) { t ->
        t.put("proposalBatch","batch-with-immutable-content")
            .put("materials",JSONArray().put(JSONObject().put("kind","card").put("key","card").put("sha256","source-revision")))
            .put("proposals",JSONArray().put(JSONObject().put("revision","proposed-revision").put("changes",JSONArray().put("original"))))
    }.put("nodes",JSONArray().put(previewNode))
    activate(recovery,previewNode,WorkspaceActor.CHIEF)
    recovery.call("organize_cards","{}") { ToolExecution(JSONObject().put("batch",preview.getString("proposalBatch")).toString()) }
    fun verifiedPreview() = StaffDeliveries.assess(preview,folder,db.calls(id)).getJSONArray("fulfilled").length() == 1
    check(verifiedPreview())
    preview.getJSONArray("proposals").getJSONObject(0).put("reviewedAt",23).put("receipt","reviewed")
    check(verifiedPreview())
    preview.getJSONArray("proposals").getJSONObject(0).getJSONArray("changes").put("unverified")
    check(!verifiedPreview())

    val late = runCatching {
        recovery.call("calculator","{}") {
            db.update(id) { it.put("epoch",2) }
            ToolExecution("late",receipts=listOf(ToolReceipt("text","late","revision")))
        }
    }
    check(late.exceptionOrNull() is java.util.concurrent.CancellationException)
    check(db.calls(id).objects().last().getString("status") == "stale_ok")
    check(runCatching { recovery.call("calculator","{}") { error("stale execution ran") } }
        .exceptionOrNull()?.message == "工单执行已失效")
    val records=db.calls(id)
    check(!records.toString().contains("redacted-fixture"))
    check(records.objects().all { it.getString("fingerprint").length==64 && it.getLong("ended")>=it.getLong("started") })
    println("PASS independent host receipts, duplicate and corrupted cards, no-progress detection, and private tool audit")
}
