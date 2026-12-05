package com.mindtravel.reduction.checks.desktopwindows.integrations

import com.mindtravel.reduction.runtime.workspace.PaperOriginal

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.runtime.workspace.TicketPaperArtifacts
import com.mindtravel.reduction.plugin.tool.search.research.WorkspaceResearchTools

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONObject
import java.io.File

internal fun verifyWorkerResearchTools(temp: File) {
    val root = File(temp, "tool-artifacts").apply { mkdirs() }
    val first = "1706.03762v7"
    val second = "2310.06825v1"
    val ticket = JSONObject().put("id","fixture").put("goal","public question").put("executor","arxiv_pdf").put("arxivId",first)
    val signal = CancelSignal()
    val retry = object : com.mindtravel.reduction.runtime.api.ToolOperationRetry { override fun <T> run(operation: () -> T): T = operation() }
    var paperAllowed = true
    var keyCalls = 0
    val catalog = WorkspaceTools("fixture") {}
    WorkspaceResearchTools({ ticket }, { change -> change(ticket); ticket }, root, signal, retry,
        { keyCalls++; "" }, { error("No query should be prepared without credentials") }).register(catalog, { paperAllowed }, { true })
    for (id in listOf(first,second)) {
        val folder = TicketPaperArtifacts.folder(root, ticket, id).apply { mkdirs() }
        File(folder,"original.pdf").writeText("%PDF-fixture-$id")
        val ref = JSONObject(catalog.invoke("arxiv_pdf",JSONObject().put("id", id)))
        check(ref.getString("arxivId") == id && ref.getString("pdfSha256") == PaperOriginal.sha(File(folder,"original.pdf").readBytes()))
        check(catalog.invoke("arxiv_pdf",JSONObject().put("id", id)) == ref.toString())
    }
    check(TicketPaperArtifacts.list(ticket).map { it.getString("arxivId") } == listOf(first,second))
    check(!ticket.has("pdfSha256") && !ticket.has("card"))
    check(ticket.getString("arxivId") == first)
    paperAllowed = false
    check(runCatching { catalog.invoke("arxiv_pdf",JSONObject().put("id",first)) }.isFailure)
    check(runCatching { catalog.invoke("alphaxiv_discover", JSONObject().put("query","private material")) }.isFailure && keyCalls == 0)
    check(runCatching { catalog.invoke("alphaxiv_discover", JSONObject().put("query","public question")) }.isFailure && keyCalls == 1)
    check(runCatching { catalog.invoke("alphaxiv_discover",JSONObject().put("topic",1)) }.isFailure && keyCalls == 2)
    check(runCatching { catalog.invoke("alphaxiv_discover",JSONObject()) }.isFailure && keyCalls == 2)
}
