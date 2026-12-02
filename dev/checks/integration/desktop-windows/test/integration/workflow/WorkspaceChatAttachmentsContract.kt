package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.checks.desktopwindows.support.testAgentRuns
import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.app.desktophost.host.WorkspaceChatAttachments
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceTicketProtocol
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.LegacyOrderEvidence
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.PersonalMaterials
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDirectory
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.app.desktophost.host.openChiefOffice

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.plugin.harness.shared.SelectedPersonalCards
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.api.workflow.ChiefAttachment
import com.mindtravel.reduction.runtime.api.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.SearchGateway
import com.mindtravel.reduction.runtime.api.model.SearchResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Original bytes, identities and access decisions are read from isolated owner stores. */
internal fun verifyWorkspaceChatAttachments(temp: File) {
    val home=File(temp,"chat-attachments").apply { mkdirs() }
    val project=File(home,"project").apply { mkdir() }
    File(project,"project.txt").writeText("Project access remains available")
    val database=File(home,"personal.sqlite3")
    val personal=PersonalStore(JdbcLedger(database))
    val bytes=listOf("%PDF-1.7\nOpaque scanned bytes: no text extraction required\u0000\u0001".toByteArray(),
        byteArrayOf(0,1,2,0xff.toByte(),42),"long Unicode original filename".toByteArray())
    val names=listOf("same.pdf","same.pdf","资料".repeat(100)+".pdf")
    val messageId=MessageId(UUID.randomUUID().toString())
    val at=1234L
    val refs=personal.transaction {
        bytes.mapIndexed { index,body -> AttachmentRef(AttachmentId.new(),names[index],"application/pdf",putBlob(body.inputStream())) }
            .also { put(PersonalMessage(messageId,"user","Inspect the attachments",at,it)) }
    }
    val descriptors=refs.map { ChiefAttachment(it.id.value,it.filename,it.mediaType,it.content.value) }
    val origin=ChiefDispatchOrigin(messageId.value,at,descriptors)
    val objects=File(home,"originals")
    val capturer=WorkspaceChatAttachments(personal)
    var settings=AppSettings(agentDirectories=listOf(AgentDirectory(project.path,true,projectId="attachments")))
    val policy=WorkspaceCardPolicy(DesktopRuntime.company, "attachments",project,{ settings },CardSources(File(home,"cards.json")),emptyList()) { WorkspaceGrant() }
    val records=JSONArray()
    fun observe(event: String, state: String, evidence: JSONObject) {
        records.put(JSONObject().put("event",event).put("state",state).put("evidence",evidence))
    }
    fun rejectOrigin(candidate: ChiefDispatchOrigin) {
        val rejected=runCatching { capturer.capture(candidate,objects,policy::requireBinding) }.isFailure
        check(rejected) { "AF04: invalid message identity was accepted" }
        observe("AF04","Saved",JSONObject().put("rejected",rejected).put("messageId",candidate.messageId))
    }
    rejectOrigin(origin.copy(messageId=UUID.randomUUID().toString()))
    rejectOrigin(origin.copy(at=at+1))
    rejectOrigin(origin.copy(attachments=descriptors.take(1)))
    rejectOrigin(origin.copy(attachments=descriptors.mapIndexed { i,item -> if(i==0)item.copy(sha256="0".repeat(64)) else item }))

    val captured=capturer.capture(origin,objects,policy::requireBinding)
    check(captured.length()==3 && captured.objects().map { it.getString("path") }.toSet().size==3)
    fun intent(value: ChiefDispatchOrigin) = WorkspaceTicketProtocol.intent("attachments",project.canonicalPath,"Inspect attachments",
        emptyList(),"",emptyList(),"",null,emptyList(),null,"",origin=value)
    val ticketDirectory=File(home,"office")
    val tickets=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(ticketDirectory,diagnostics={null})
    val request=UUID.randomUUID().toString()
    val id=tickets.submit(request,intent(origin),JSONObject().put("project","attachments").put("root",project.canonicalPath)
        .put("goal","Inspect attachments").put("sources",JSONArray()).put("chatAttachments",captured))
    val ticket=tickets.detail(id)
    val originals=TaskOriginals(objects,File(home,"ticket"))
    val frozen=originals.references(ticket)
    check(frozen.size==3 && frozen.all { it.source=="chat_attachment" && it.mediaType=="application/pdf" })
    check(frozen.map { it.name }==names)
    check(frozen.all { it.path.substringAfterLast('/').toByteArray(Charsets.UTF_8).size <= 96 })
    for ((index, ref) in frozen.withIndex()) {
        originals.verify(ref)
        check(File(objects,ref.sha256).readBytes().contentEquals(bytes[index]))
    }
    val catalog=com.mindtravel.reduction.app.desktophost.host.TicketContext(100).attachments(ticket.getJSONArray("chatAttachments"))
    check(catalog.objects().all { !it.has("text") && !it.has("base64") && !it.getBoolean("contentRead") && it.getString("path").startsWith("/input/attachments/") })
    observe("AF05","Bound",JSONObject().put("ticket",id).put("originals",captured)
        .put("digests",JSONArray(frozen.map { it.sha256 })))

    val inputs=WorkspaceShellInputs(project,policy,originals,ticket)
    check(inputs.access(policy::requireBinding).root==project.toPath().toRealPath())
    check(inputs.description().getBoolean("writable") && inputs.description().getString("source")=="workspace")
    val damaged=File(objects,frozen.first().sha256)
    damaged.writeBytes(byteArrayOf(99))
    val refused=runCatching { inputs.copyTo(Files.createTempDirectory(home.toPath(),"damaged-"),policy::requireBinding) }.isFailure
    check(refused) { "AF07: damaged frozen original was mounted" }
    observe("AF07","Bound",JSONObject().put("rejected",refused).put("reason","digest"))
    damaged.writeBytes(bytes.first())
    val allowed=settings
    settings=settings.copy(agentDirectories=emptyList())
    val denied=runCatching { inputs.copyTo(Files.createTempDirectory(home.toPath(),"revoked-"),policy::requireBinding) }.isFailure
    check(denied) { "AF07: revoked workspace mounted attachments" }
    observe("AF07","Bound",JSONObject().put("rejected",denied).put("reason","authorization"))
    settings=allowed

    val mounted=Files.createTempDirectory(home.toPath(),"input-")
    inputs.copyTo(mounted,policy::requireBinding)
    val workspace = inputs.access(policy::requireBinding)
    workspace.check()
    check(Files.readString(requireNotNull(workspace.root).resolve("project.txt")) == "Project access remains available")
    check(Files.notExists(mounted.resolve("project.txt"))) { "AF06: live project file was copied into /input" }
    val readHashes=frozen.mapIndexed { index,ref ->
        val body=Files.readAllBytes(mounted.resolve(ref.path))
        check(body.contentEquals(bytes[index])) { "AF06: mounted bytes differ" }
        StaffDeliveries.digest(body)
    }
    observe("AF06","Ready",JSONObject().put("ticket",id).put("readHashes",JSONArray(readHashes))
        .put("paths",JSONArray(frozen.map { "/input/"+it.path })).put("workspaceWritable",inputs.description().getBoolean("writable")))

    val reopened=WorkspaceChatAttachments(PersonalStore(JdbcLedger(database)))
    check(reopened.capture(origin,objects,policy::requireBinding).similar(captured))
    val restored=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(ticketDirectory,diagnostics={null})
    check(restored.existing(request,intent(origin))==id)
    val replay=Files.createTempDirectory(home.toPath(),"input-reopened-")
    WorkspaceShellInputs(project,policy,TaskOriginals(objects,File(home,"ticket")),restored.detail(id)).copyTo(replay,policy::requireBinding)
    val replayHashes=frozen.map { StaffDeliveries.digest(Files.readAllBytes(replay.resolve(it.path))) }
    check(replayHashes==readHashes)
    check(intent(origin.copy(attachments=descriptors.reversed()))!=intent(origin))
    check(runCatching { restored.existing(request,intent(origin.copy(attachments=descriptors.reversed()))) }.isFailure)
    observe("AF08","Ready",JSONObject().put("ticket",id).put("reusedTicket",restored.existing(request,intent(origin)))
        .put("readHashes",JSONArray(replayHashes)))

    verifyChatAttachmentDispatchAuthorization(File(home,"dispatch-authorization").apply { mkdirs() })

    val report=File(home,"observed.json").apply { writeText(JSONArray().put(JSONObject().put("name","frozen-chat-originals").put("records",records)).toString()) }
    val root=File(requireNotNull(System.getenv("REDUCTION_ROOT")))
    val checker=File(root,"dev/checks/plugin/harness/agent-company/chat-attachments.mjs")
    val process=ProcessBuilder("node",checker.path,"--trace",report.path).inheritIO().start()
    if (!process.waitFor(30,java.util.concurrent.TimeUnit.SECONDS)) { process.destroyForcibly(); error("Chat attachment state check timed out") }
    check(process.exitValue()==0) { "Chat attachment state machine rejected the observations" }
    println("PASS AF04-AF08 chat original identity, freeze, input bytes, denial and replay")
}

/** Changes the real grant after bytes have begun copying, then inspects the real intake ledger. */
private fun verifyChatAttachmentDispatchAuthorization(home: File) {
    fun folder(name: String)=File(home,name).apply { mkdirs() }
    val project=folder("project")
    val chiefRoot=folder("chief")
    val personal=PersonalStore(JdbcLedger(File(home,"personal.sqlite3")))
    val message=MessageId.new()
    val ref=personal.transaction {
        val original=AttachmentRef(AttachmentId.new(),"opaque.pdf","application/pdf",
            putBlob(ByteArray(256*1024) { (it%251).toByte() }.inputStream()))
        put(PersonalMessage(message,"user","Read original",1,listOf(original)))
        original
    }
    val origin=ChiefDispatchOrigin(message.value,1,listOf(ChiefAttachment(ref.id.value,ref.filename,ref.mediaType,ref.content.value)))
    var settings=AppSettings(agentDirectories=listOf(AgentDirectory(project.path,true,projectId="attachment-guard")))
    val originalSettings=settings
    val settingsLock=Any()
    val orders=com.mindtravel.reduction.app.desktophost.host.WorkOrders(File(home,"orders.sqlite3"))
    val runs=testAgentRuns(File(home,"runs.sqlite3"))
    val workflow=AgentWorkflow()
    val materials=PersonalMaterials(folder("materials"),SelectedPersonalCards(personal),PersonalLog(folder("log")),
        folder("replays"),MemoStore(personal),CardRepository(personal,folder("card-cache"))::cardWriteScope)
    val office=openChiefOffice(chiefRoot,{settings},object:ChatGateway {
        override fun stream(request:ChatRequest,onEvent:(ChatStreamEvent)->Unit) { error("Fixture has no model service") }
    },orders,materials,com.mindtravel.reduction.app.desktophost.host.LegacyOrderEvidence(runs,workflow, DesktopRuntime.company),{ _, _, _ -> null },CardSources(File(home,"card-sources.json")),ToolPlugins(folder("plugins")),emptyList(),{chief ->
        StaffDirectory(chief,runs,workflow,orders) { settings.agentDirectories }
    },{_,_,_,_->error("Fixture has no card mutations")},chatAttachments=WorkspaceChatAttachments(personal),platform = com.mindtravel.reduction.app.desktophost.host.DesktopRuntime.company, alphaXivKey ={""})
    val expected=AssistantWorkspaceAccess.resolve(settings,office::questionScope)
    var revokeOnCopy=true
    var revokedDuringCopy=false
    val checkAccess: () -> Unit = {
        val partial=File(chiefRoot,"source-originals").walkTopDown().any {
            it.isFile && it.name.startsWith(".chat-attachment-") && it.length()>0
        }
        if(revokeOnCopy && partial) {
            synchronized(settingsLock) {
                settings=settings.copy(agentDirectories=settings.agentDirectories.map { it.copy(writable=false) })
            }
            revokedDuringCopy=true
        }
        check(expected==AssistantWorkspaceAccess.resolve(settings,office::questionScope)) { "Dispatch authorization changed" }
    }
    val commit: (() -> String) -> String = { action -> synchronized(settingsLock) { checkAccess(); action() } }
    fun request()=JSONObject().put("request",UUID.randomUUID().toString()).put("project","attachment-guard")
        .put("goal","Read the original without changing it").put("files",JSONArray())
    val ledger=JdbcLedger(File(chiefRoot,"tickets.sqlite3"))
    fun count(table:String)=ledger.transaction { it.rows("SELECT count(*) FROM $table").single().single().toInt() }
    val rejected=runCatching { office.submitForConversation(request(),null,origin,checkAccess,commit) }.exceptionOrNull()
    check(revokedDuringCopy && rejected?.message=="Dispatch authorization changed") { "AF04: same-root grant change did not stop capture" }
    check(count("ticket")==0 && count("intake")==0) { "AF04: revoked capture persisted an intake or ticket" }
    revokeOnCopy=false
    settings=originalSettings
    val acceptedRequest=request()
    val accepted=office.submitForConversation(acceptedRequest,null,origin,checkAccess,commit)
    check(count("ticket")==1 && count("intake")==1) { "AF05: unchanged authorization did not commit one ticket" }
    check(office.submitForConversation(acceptedRequest,null,origin,checkAccess,commit).getString("id")==accepted.getString("id"))
    settings=settings.copy(agentDirectories=settings.agentDirectories.map { it.copy(writable=false) })
    check(runCatching { office.submitForConversation(acceptedRequest,null,origin,checkAccess,commit) }.isFailure) {
        "AF04: a reused ticket bypassed the original dispatch scope"
    }
    check(count("ticket")==1 && count("intake")==1)
}
