package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy



import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import java.io.File
import java.nio.file.Files
import java.util.Base64
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.json.JSONArray
import org.json.JSONObject

internal fun verifyWorkspaceSourcePages(temp: File) {
    verifyWorkspaceChatAttachments(temp)
    val project = File(temp,"project-sources").apply { mkdirs() }
    val nested = File(project,"separate-project").apply { mkdir() }
    val control = File(project,"host-control").apply { mkdir() }
    val git = File(project,".git").apply { mkdir() }
    for (folder in listOf(nested,control,git)) File(folder,"secret").writeText("private")
    val outside = File(temp,"external-source.txt").apply { writeText("outside") }
    // Windows installations without developer mode do not grant link creation to ordinary test users.
    val link = File(project,"redirect").toPath()
    val linked = runCatching { Files.createSymbolicLink(link,outside.toPath()) }.isSuccess
    val credentialFiles = listOf("local.env",".env",".env.production","keystore.properties","local.properties","release.jks","release.pem",
        "signing.key.bak","keystore.properties.bak","harness.sqlite3-wal",".npmrc")
    credentialFiles.forEach { File(project,it).writeText("private-release-fixture") }
    File(project,"local.env.example").writeText("PUBLIC_EXAMPLE")
    listOf("keystore","backup","native-agent-runs",".ssh").forEach { name ->
        File(File(project,name).apply { mkdir() },"sensitive.txt").writeText("private-release-fixture")
    }
    val copiedProfile = File(project,".config/reduction").apply { mkdirs() }
    File(copiedProfile,"settings.json").writeText("private-release-fixture")
    val code = File(project,"src").apply { mkdir() }
    val source = File(code,"结构体.kt")
    val body = "x".repeat(3999) + "🌠" + "\nstruct Player { int score; }\n"
    source.writeText(body)
    File(code,"data.bin").writeBytes(byteArrayOf(70,0,1))
    File(code,"invalid.kt").writeBytes(byteArrayOf(0xc0.toByte(),0xaf.toByte()))
    File(code,"empty.kt").writeText("")
    repeat(48) { File(project,"read-$it").writeText("fixture") }
    val roots = listOf(AgentDirectory(project.path,false,projectId="code"),AgentDirectory(nested.path,true,projectId="other"))
    var settings = AppSettings(opencodeEnabled=true,agentDirectories=roots)
    val access = WorkspaceCardPolicy(DesktopRuntime.company, "code",project,{ settings },CardSources(File(temp,"source-mounts.json")),listOf(control)) { WorkspaceGrant() }
    val reader = com.mindtravel.reduction.app.desktophost.host.TicketContext(100,WorkspaceSourcePages(project,access::requireFile) {})
    val root = requireNotNull(reader.projectSource).getString("ref")
    check(requireNotNull(reader.projectSource).getString("tool") == "read")
    val dir = reader.workspacePage(root,0)
    val next = reader.workspacePage(dir.getString("ref"),dir.getInt("nextOffset"))
    val entries = dir.getJSONArray("entries").objects() + next.getJSONArray("entries").objects()
    check(entries.map { it.getString("name") }.distinct().size == 51 && !next.has("nextOffset"))
    check(entries.any { it.getString("name") == "local.env.example" })
    for (hidden in credentialFiles + listOf("keystore/sensitive.txt","backup/sensitive.txt","native-agent-runs/sensitive.txt",".ssh/sensitive.txt")) {
        check(entries.none { it.getString("name") == hidden.substringBefore('/') })
        check(runCatching { reader.workspacePage("$root/path/$hidden",0) }.isFailure)
    }
    val copied = entries.single { it.getString("name") == ".config" }.getString("ref")
    check(reader.workspacePage(copied,0).getJSONArray("entries").length() == 0)
    check(runCatching { reader.workspacePage("$root/path/.config/reduction/settings.json",0) }.isFailure)
    val src = entries.single { it.getString("name") == "src" }.getString("ref")
    val files = reader.workspacePage(src,0).getJSONArray("entries").objects().associateBy { it.getString("name") }
    val ref = files.getValue(source.name).getString("ref")
    val first = reader.workspacePage(ref,0)
    val version = first.getString("ref")
    val last = reader.workspacePage(version,first.getInt("nextOffset"))
    check(first.getString("text") + last.getString("text") == body && !last.has("nextOffset"))
    check(first.getString("sha256") == StaffDeliveries.digest(source.readBytes()) && first.getInt("chars") == body.length)
    check(reader.workspacePage(version,4000).getString("text").startsWith("🌠"))
    check(reader.workspacePage(files.getValue("empty.kt").getString("ref"),0).getString("text").isEmpty())
    for (file in listOf("data.bin","invalid.kt"))
        check(runCatching { reader.workspacePage(files.getValue(file).getString("ref"),0) }.isFailure)
    for (target in listOf(".git/secret","host-control/secret","separate-project/secret","../external-source.txt","/etc/passwd")) {
        check(runCatching { reader.workspacePage("$root/path/$target",0) }.isFailure)
    }
    if (linked) check(runCatching { reader.workspacePage("$root/path/redirect",0) }.isFailure)
    check(runCatching { reader.workspacePage(ref,20) }.isFailure)
    source.writeText("changed")
    check((runCatching { reader.workspacePage(version,first.getInt("nextOffset")) }.exceptionOrNull() as? ToolProblem)?.code == "version_conflict")
    File(project,"new-file").writeText("")
    check((runCatching { reader.workspacePage(dir.getString("ref"),dir.getInt("nextOffset")) }.exceptionOrNull() as? ToolProblem)?.code == "version_conflict")
    settings = settings.copy(agentDirectories=roots + AgentDirectory(code.path,false,projectId="new-owner"))
    check(runCatching { reader.workspacePage(ref,0) }.isFailure)
    check(runCatching { com.mindtravel.reduction.app.desktophost.host.TicketContext(100).workspacePage(root,0) }.isFailure)
    settings = settings.copy(agentDirectories = roots)
    verifyFrozenInputs(temp, project, access)
    println("PASS workspace source browsing, Unicode pagination, revision pinning, private directories and live grant changes")
}

private fun verifyFrozenInputs(temp: File, project: File, access: WorkspaceCardPolicy) {
    val file = File(project, "receipt.pdf")
    PDDocument().use { pdf ->
        val page = PDPage()
        pdf.addPage(page)
        PDPageContentStream(pdf, page).use { stream ->
            stream.beginText()
            stream.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 16f)
            stream.newLineAtOffset(30f, 720f)
            stream.showText("Sample amount: 42")
            stream.endText()
        }
        pdf.save(file)
    }
    val bytes = file.readBytes()
    val objects = File(temp, "inputs")
    val originals = TaskOriginals(objects, File(temp, "ticket"))
    val pages = WorkspaceSourcePages(project, access::requireFile, access::requireBinding)
    val options = pages.originalOptions(WorkspaceSourcePages.ROOT, 0)
    check(options.getJSONArray("items").objects().none { it.getString("name") == ".env" })
    check(runCatching { pages.originalOptions(WorkspaceSourcePages.ROOT + "/path/receipt.pdf", 0) }.isFailure)
    val capture = pages.inspectSource(file.name,TaskOriginals.inputLimit(file.name)) { snapshot ->
        TaskOriginals.captureInput(objects,file.name,snapshot)
    }
    val ticket = JSONObject().put("sources", JSONArray().put(capture))
    val original = originals.references(ticket).single()
    check(original.kind == "input" && original.sha256 == StaffDeliveries.digest(bytes))
    val context = com.mindtravel.reduction.app.desktophost.host.TicketContext(10)
    context.files(ticket.getJSONArray("sources"))
    val readable = context.workspacePage("file/0",0)
    check("Sample amount: 42" in readable.getString("text"))
    check(readable.getString("sha256") == capture.getString("textSha256"))
    check(capture.getString("textSha256") != original.sha256)
    file.writeText("replacement")
    check(Base64.getDecoder().decode(originals.page(original,0).getString("base64")).contentEquals(bytes))
    check(runCatching { pages.inspectSource("../external-source.txt",32768) {} }.isFailure)
}
