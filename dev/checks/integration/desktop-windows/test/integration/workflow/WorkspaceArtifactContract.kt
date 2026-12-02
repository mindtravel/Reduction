package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.runtime.workspace.TaskOriginals

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy



import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceArtifactAccess
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun verifyWorkspaceArtifacts(temp: File): JSONArray {
    val root = File(temp, "artifact-workspace").apply { mkdirs() }
    val state = File(temp, "artifact-ticket").apply { mkdirs() }
    var settings = AppSettings(opencodeEnabled = true, agentDirectories = listOf(AgentDirectory(root.path, false, projectId="demo")))
    val policy = WorkspaceCardPolicy(DesktopRuntime.company, "demo",root,{ settings },CardSources(File(temp,"artifact-mounts.json")),emptyList()) {
        WorkspaceGrant(card = setOf("read","deliver"))
    }
    val access = WorkspaceArtifactAccess(root,policy) {}
    val required = JSONObject().put("id","bundle").put("kind","zip").put("path","report.zip")
        .put("entries",JSONArray().put(JSONObject().put("path","proof.txt").put("type","file")))
    val node = JSONObject().put("id","n1").put("deliverables",JSONArray().put(JSONObject()
        .put("id","result").put("kind","zip").put("subject","report.zip").put("requirementId","bundle")))
    val ticket = JSONObject().put("nodes",JSONArray().put(node)).put("goal","Deliver the report")
        .put("artifactSource","work")
        .put("deliveryContract",JSONObject().put("version",1).put("requirements",JSONArray().put(required)))
    val calls = JSONArray()
    fun assess() = StaffDeliveries.assess(ticket,state,calls,access)
    fun receipt() = assess().getJSONArray("fulfilled").getJSONObject(0).getJSONObject("receipt")
    fun missing() = assess().getJSONArray("missing").getJSONObject(0)
    val traces = JSONArray()
    val trace = JSONArray()
    fun observe(event: String) {
        val progress = assess()
        val state = if (progress.getJSONArray("missing").length() > 0) "Missing"
            else if (ticket.optString("status") == "done") "Frozen" else "Verified"
        trace.put(JSONObject().put("event",event).put("state",state))
    }
    val bytes = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("proof.txt"))
            zip.write("Verified".toByteArray())
            zip.closeEntry()
        }
    }.toByteArray()
    val expected = StaffDeliveries.digest(bytes)
    val file = File(root,"report.zip").apply { writeText("An unrelated project namesake") }
    check("report.zip" in missing().getString("reason"))
    observe("A02")
    val privateOutput = File(TaskOriginals.workFolder(state).apply { mkdirs() }, "report.zip")
    privateOutput.writeBytes(bytes)
    ticket.put("deliveryProgress", assess())
    check(receipt().getString("revision") == expected && receipt().getString("source") == "work")
    observe("A05")
    check(TaskOriginals(File(temp, "unused-shell-input-objects"), state).references(ticket).single().sha256 == expected)
    check(privateOutput.delete())
    file.writeBytes(bytes)
    check(missing().getString("reason").contains("report.zip"))
    observe("A03")
    privateOutput.writeBytes(bytes)
    observe("A05")
    ticket.put("deliveryProgress",assess()).put("status","done")
    privateOutput.writeText("Changed after completion")
    check(receipt().getString("revision") == expected && receipt().getString("source") == "work")
    observe("A04")
    traces.put(trace)
    ticket.remove("status")
    node.getJSONArray("deliverables").getJSONObject(0).put("source","workspace")
    ticket.put("deliveryProgress", assess())
    check(receipt().getString("source") == "workspace" && receipt().getString("revision") == expected)
    traces.put(JSONArray().put(JSONObject().put("event","A01")
        .put("state",if (assess().getJSONArray("missing").isEmpty) "Verified" else "Missing")))
    node.getJSONArray("deliverables").getJSONObject(0).remove("source")
    ticket.remove("artifactSource")
    check(receipt().getString("source") == "workspace")
    val legacy = JSONObject(ticket.toString()).apply { remove("deliveryProgress") }
    check(file.delete())
    privateOutput.writeBytes(bytes)
    val legacyProgress = StaffDeliveries.assess(legacy,state,calls,access)
    check(legacyProgress.getJSONArray("missing").isEmpty)
    check(legacyProgress.getJSONArray("fulfilled").getJSONObject(0).getJSONObject("receipt").getString("source") == "work")
    legacy.put("deliveryProgress",legacyProgress).put("status","done")
    privateOutput.writeText("Changed after legacy completion")
    check(StaffDeliveries.assess(legacy,state,calls,access).getJSONArray("missing").isEmpty)
    file.writeBytes(bytes)
    val originals = TaskOriginals(File(temp, "unused-input-objects"), state)
    val received = originals.references(ticket).single()
    check(received.kind == "output" && received.sha256 == expected)
    file.writeText("Not a ZIP file")
    check(missing().has("reason"))
    check(Base64.getDecoder().decode(originals.page(received, 0).getString("base64")).contentEquals(bytes))
    ticket.put("status", "done")
    check(receipt().getString("revision") == expected)
    ticket.remove("status")
    file.writeBytes(bytes)

    fun submit(html: String, refs: List<AttachmentRef> = emptyList()) {
        val id = UUID.randomUUID().toString()
        val call = UUID.randomUUID().toString()
        val op = UUID.randomUUID().toString()
        val card = CardSnapshot("Report",html,id,"",refs) { bytes.inputStream() }
        CardDeliveries.record(state,ticket,id,card)
        ticket.getJSONObject("deliveredCards").getJSONObject(id)
            .put("releaseCallId",call).put("callId",call).put("operationId",op).put("node","n1").put("slot","result")
        calls.put(JSONObject().put("callId",call).put("operationId",op).put("tool","card")
            .put("node","n1").put("slot","result").put("status","ok").put("receipts",JSONArray()
                .put(JSONObject().put("kind","card").put("ref",id).put("revision",card.hash))))
    }
    val payload = Base64.getEncoder().encodeToString(bytes)
    submit("""<a download="report.zip" href="data:application/zip;base64,$payload">Download</a>""")
    check(receipt().getString("source") == "card" && receipt().getString("revision") == expected)
    // The new card replaces this slot. Both an older valid card and a valid file still exist.
    submit("""<a href="https://example.invalid/report.zip" download="report.zip">Download</a>""")
    check("最新成果卡" in missing().getString("reason"))
    val ref = AttachmentRef(AttachmentId.new(),"report.zip","application/zip",BlobHash.of(bytes))
    submit("""<a href="media:${ref.id.value}">Report</a><a download="report.zip" href="data:application/zip;base64,$payload">Download</a>""",listOf(ref))
    check(receipt().getString("attachmentId") == ref.id.value && receipt().getString("revision") == expected)
    submit("""<a download="report.zip" href="data:text/plain,other">Download</a>""",listOf(ref))
    check(!missing().getBoolean("retryable"))
    settings = settings.copy(agentDirectories = emptyList())
    val denied = missing()
    check(!denied.getBoolean("retryable") && "授权" in denied.getString("reason"))
    println("PASS task-result-delivery A01 A02 A03 A04 A05: explicit source, namesakes, repair, frozen bytes and legacy workspace receipts")
    return traces
}
