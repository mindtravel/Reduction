package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.managed

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.plugin.standard.cards.tools.CardCommit
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool
import com.mindtravel.reduction.runtime.api.card.CardWriteTarget
import com.mindtravel.reduction.plugin.standard.cards.tools.read
import com.mindtravel.reduction.plugin.standard.cards.tools.save

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceCallAudit
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal fun verifyWorkspaceCardCommits(temp: File) {
    val folder = File(temp,"workspace-card-commit").apply { mkdirs() }
    val project = File(folder,"project").apply { mkdirs() }
    val exports = File(folder,"exports")
    val cards = testCards(File(folder,"cards"))
    val unbound: CardCommit? = null
    val frozenId = cards.create("版本测试/原位置","original").value
    val frozenWrite = CardWriteTarget.read(cards,frozenId)
    check(cards.rename(frozenId,"版本测试/已移动"))
    check(unbound.save(cards,frozenWrite,"stale") == "version_conflict")
    check(cards.read(frozenId) == "original" && cards.pathOf(frozenId) == "版本测试/已移动")
    val currentWrite = CardWriteTarget.read(cards,frozenId)
    check(unbound.save(cards,currentWrite,"edited") == "saved")
    val committed = cards.resolve(frozenId)
    check(unbound.save(cards,currentWrite,"edited") == "saved" && cards.resolve(frozenId) == committed)
    check(unbound.save(cards,currentWrite,"different retry") == "operation_conflict" && cards.resolve(frozenId) == committed)
    val newWrite = CardWriteTarget.read(cards,"版本测试/新位置",allowCreate=true)
    cards.create("版本测试/新位置","someone else")
    check(unbound.save(cards,newWrite,"stale creation") == "path_conflict")
    check(cards.read("版本测试/新位置") == "someone else")
    cards.delete(frozenId)
    check(runCatching { CardWriteTarget.read(cards,frozenId,allowCreate=true) }.isFailure)
    val path = "Allowed/Original"
    val moved = "Allowed/Moved"
    val newPath = "Allowed/New"
    val id = cards.create(path,"original").value
    val all = WorkspaceGrant(card=setOf("read","edit","deliver","export"),cardNames=setOf(path,moved,newPath))
    var grant = all
    val initial = AppSettings(opencodeEnabled=true,agentDirectories=listOf(AgentDirectory(project.path,false,projectId="personal")))
    var settings = initial
    var beforeCheck: () -> Unit = {}
    val policy = WorkspaceCardPolicy(DesktopRuntime.company, "personal",project,{ settings },CardSources(File(folder,"mounts")),emptyList()) { grant }
    val catalog = WorkspaceTools({ grant }) { beforeCheck() }
    val db = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(File(folder,"office"))
    val ticket = db.submit(UUID.randomUUID().toString(),"commit-check",JSONObject().put("project","personal").put("root",project.path)
        .put("goal","fixture").put("sources",JSONArray()))
    val epoch = requireNotNull(db.claim("personal")).getInt("epoch")
    val node = JSONObject().put("id","test").put("actor","staff").put("status","running").put("attempts",1)
    db.update(ticket) { it.put("nodes",JSONArray().put(node)) }
    fun audit() = WorkspaceCallAudit(db,ticket,epoch,catalog::authorize,catalog::effect).also { it.begin(node,WorkspaceActor.STAFF) }
    val first = audit()
    var renders = 0
    var projection: (Int) -> Unit = {}
    val files = CardFiles(DesktopRuntime.company, cards,exports,desktopPublicPrivacy(selected = { projection(++renders); null }))
    val tool = CardTool(cards,files,initial,libraryRoot=project)
    tool.managed(policy).register(catalog,{ tool },first::lifecycleOperationId,{ _,_ -> },{ _,_ -> },first::requireRunningCall)
    val guarded = catalog.tools.single()
    val registry = ToolRegistry(listOf(guarded),observe=first::callWithContext)
    fun request(target: String, op: JSONObject) = JSONObject().put("card",target).put("do",op)
    fun call(target: String, op: JSONObject) = registry.executeWithOutcome("card",request(target,op).toString())
    fun revision() = JSONObject(registry.executeWithOutcome("card",JSONObject().put("card",id).toString()).text).getString("revision")
    // Lose the reply after the actual transaction, then query from a fresh audit on the same ticket.
    check(cards.save(id,"<!doctype html><html><body><table><tr><td>before</td></tr></table></body></html>"))
    val readTable=JSONObject(call(id,JSONObject().put("blocks",true)).text)
    val table=readTable.getJSONArray("blocks").getJSONObject(0)
    val update=JSONObject().put("action","table.cell.replace").put("tableRef",table.getString("tableRef"))
        .put("revision",readTable.getString("revision")).put("row",1).put("column",1).put("old","before").put("text","after")
    check(runCatching { first.call("card",request(id,update).toString()) { raw ->
        check(JSONObject(guarded.executeWithOutcome(raw).text).getString("status")=="saved")
        error("lost table reply")
    } }.exceptionOrNull()?.message=="lost table reply")
    val uncertain=call(id,update)
    check(uncertain.errorCode=="reconcile_write")
    val token=Regex("[0-9a-f]{64}").find(uncertain.text)!!.value
    val verify=JSONObject().put("action","table.reconcile").put("operationId",token)
    val proof=JSONObject(call(id,verify).text)
    check(proof.getString("status")=="confirmed" && proof.getJSONObject("receipt").getString("cardId")==id)
    val savedTable=cards.resolve(id)
    check(JSONObject(call(id,update).text).getString("operationId")==token && cards.resolve(id)==savedTable)
    val aborted=JSONObject(update.toString()).put("revision",cards.lifecycleRevision(id)).put("old","after").put("text","recovered")
    check(runCatching { first.call("card",request(id,aborted).toString()) { error("before commit") } }
        .exceptionOrNull()?.message=="before commit")
    val blocked=call(id,aborted)
    check(blocked.errorCode=="reconcile_write")
    val pendingToken=Regex("[0-9a-f]{64}").find(blocked.text)!!.value
    check(JSONObject(call(id,JSONObject().put("action","table.reconcile").put("operationId",pendingToken)).text)
        .getString("status")=="no_receipt")
    check(JSONObject(call(id,aborted).text).getString("operationId")==pendingToken &&
        org.jsoup.Jsoup.parse(cards.document(id)!!).select("td").single().text()=="recovered")
    check(cards.save(id,"original"))
    fun failed(block: () -> ToolExecution): String = runCatching(block).fold({ output ->
        check(output.status == ToolExecution.Status.FAILED) { output.text }
        output.text
    }, { it.toString() })

    val revision = revision()
    val original = cards.resolve(id)
    var sawUncommitted = false
    beforeCheck = {
        if (cards.resolve(id)?.document?.contains("forbidden edit") == true) {
            sawUncommitted = true
            grant = all.copy(card=setOf("read"))
        }
    }
    val editFailure = failed { call(id,JSONObject().put("replace","forbidden edit").put("revision",revision)) }
    check(sawUncommitted && cards.resolve(id) == original) { editFailure }
    grant = all
    var superseded = false
    beforeCheck = {
        if (!superseded && cards.resolve(id)?.document?.contains("old attempt") == true) {
            superseded = true
            db.update(ticket) { it.getJSONArray("nodes").getJSONObject(0).put("attempts",2) }
        }
    }
    failed { call(id,JSONObject().put("replace","old attempt").put("revision",revision)) }
    check(superseded && cards.resolve(id) == original)
    db.update(ticket) { it.put("nodes",JSONArray().put(node)) }
    beforeCheck = {
        if (cards.listAttachments(id).isNotEmpty()) settings = initial.copy(agentDirectories=emptyList())
    }
    val input = File(project,"input.txt").apply { writeText("isolated attachment") }
    val attachFailure = failed { call(path,JSONObject().put("attach",input.name)) }
    check(settings.agentDirectories.isEmpty() && cards.resolve(id) == original) { attachFailure }
    settings = initial
    beforeCheck = {}
    projection = { count -> if (count == 2) grant = all.copy(card=setOf("read","edit","deliver")) }
    failed { call(path,JSONObject().put("export","zip")) }
    check(renders >= 2 && exports.listFiles().orEmpty().isEmpty())
    grant = all
    val replacementDir = File(folder,"wrong-destination").apply { mkdirs() }
    val link = File(folder,"link-probe").toPath()
    val supportsLinks = runCatching { java.nio.file.Files.createSymbolicLink(link,replacementDir.toPath()) }.isSuccess
    if (supportsLinks) {
        java.nio.file.Files.delete(link)
        val exportProbe = cards.create(moved,"destination probe").value
        val hold = File(folder,"original-exports")
        var publications = 0
        projection = {
            if (++publications == 2) {
                java.nio.file.Files.move(exports.toPath(),hold.toPath())
                java.nio.file.Files.createSymbolicLink(exports.toPath(),replacementDir.toPath())
            }
        }
        failed { call(exportProbe,JSONObject().put("export","zip")) }
        check(publications == 2 && replacementDir.listFiles().orEmpty().isEmpty())
        java.nio.file.Files.delete(exports.toPath())
        java.nio.file.Files.move(hold.toPath(),exports.toPath())
        check(cards.delete(exportProbe))
    }
    val renamedDuringRender = cards.create(moved,"private after move").value
    var moveDuringProjection = true
    projection = {
        if (moveDuringProjection) {
            moveDuringProjection = false
            check(cards.rename(renamedDuringRender,"Private/Hidden"))
        }
    }
    failed { call(renamedDuringRender,JSONObject().put("export","zip")) }
    check(cards.pathOf(renamedDuringRender) == "Private/Hidden" && exports.listFiles().orEmpty().isEmpty())
    projection = {}

    val rows = JSONObject().put("rows",JSONArray().put(JSONArray().put("single append")))
    val ready = CountDownLatch(1)
    val dispatched = CountDownLatch(1)
    val competitor = audit()
    val inFlight = FutureTask {
        runCatching {
            first.call("card",request(path,rows).put("do",rows.toString()).toString()) { args ->
                ready.countDown()
                check(dispatched.await(20,TimeUnit.SECONDS))
                val output = guarded.executeWithOutcome(args)
                check(output.status == ToolExecution.Status.SUCCEEDED) { output.text }
                error("lost fixture receipt")
            }
        }.exceptionOrNull()
    }
    Thread(inFlight,"card-commit-test").start()
    check(ready.await(20,TimeUnit.SECONDS))
    try {
        check(competitor.call("card",request(id,rows).toString()) { error("duplicate concurrent write") }.errorCode == "reconcile_write")
    } finally { dispatched.countDown() }
    check(inFlight.get(20,TimeUnit.SECONDS)?.message == "lost fixture receipt")
    check(call("Original",rows).errorCode == "reconcile_write")
    check(org.jsoup.Jsoup.parse(requireNotNull(cards.document(id))).select("table").size == 1)
    check(cards.rename(id,moved))
    val replacement = cards.create(path,"replacement").value
    check(call(path,rows).errorCode == "reconcile_write" && cards.resolve(replacement)?.document == "replacement")
    check(call(moved,rows).errorCode == "reconcile_write")
    check(call(replacement,rows).status == ToolExecution.Status.SUCCEEDED)
    check(org.jsoup.Jsoup.parse(requireNotNull(cards.document(replacement))).select("table").size == 1)

    val firstBlock = JSONObject().put("text","first paragraph")
    val lostCreation = runCatching {
        first.call("card",request(newPath,firstBlock).toString()) { args ->
            check(guarded.executeWithOutcome(args).status == ToolExecution.Status.SUCCEEDED)
            error("creation reply lost")
        }
    }
    check(lostCreation.exceptionOrNull()?.message == "creation reply lost")
    val newId = cards.idOf(newPath).value
    check(call(newId,firstBlock).errorCode == "reconcile_write")
    check(org.jsoup.Jsoup.parse(requireNotNull(cards.document(newId))).select("p").count { it.text() == "first paragraph" } == 1)

    // The current ledger rejects a card reservation with no resource identity before it can execute.
    val unidentified = request(moved,JSONObject().put("text","unidentified"))
    val hash = StaffDeliveries.digest(StaffDeliveries.canonical(unidentified).toByteArray())
    val operation = StaffDeliveries.digest(JSONArray(listOf(ticket,"test","card",hash)).toString().toByteArray())
    check(runCatching {
        db.startCall("unidentified",ticket,"test",epoch,1,WorkspaceActor.STAFF,"card",hash,"",operation,true)
    }.isFailure)
}
