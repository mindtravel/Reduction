package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime

import com.mindtravel.reduction.runtime.workspace.PaperOriginal

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceReadTool
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool

import com.mindtravel.reduction.plugin.tool.search.research.WorkspaceResearchTools

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.apache.pdfbox.pdmodel.*
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.json.JSONObject
import org.jsoup.Jsoup
import java.awt.Color
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO

internal fun verifyPdfReading(root:File) {
    val temp = File(root,"pdf-reading").apply { mkdirs() }
    val file = File(temp,"chart.pdf")
    PDDocument().use { doc ->
        doc.addPage(PDPage())
        val chart = PDPage()
        doc.addPage(chart)
        PDPageContentStream(doc,chart).use { draw ->
            draw.setNonStrokingColor(Color.BLUE)
            draw.addRect(72f,72f,150f,240f)
            draw.fill()
            draw.beginText()
            draw.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA),12f)
            draw.newLineAtOffset(72f,335f)
            draw.showText("Figure 1: measured throughput")
            draw.endText()
        }
        doc.save(file)
    }
    val paperId = "2310.06825v1"
    val cache = File(temp,"page-tool-paper").apply { mkdirs() }
    file.copyTo(File(cache,"original.pdf"))
    val ticket = JSONObject().put("id","fixture").put("goal","inspect a figure").put("arxivId",paperId)
    val signal = com.mindtravel.reduction.runtime.api.CancelSignal()
    var enabled = true
    val research = WorkspaceTools("fixture") {}
    val researchTools = WorkspaceResearchTools({ ticket }, { save -> save(ticket); ticket }, cache, signal,
        object : com.mindtravel.reduction.runtime.api.ToolOperationRetry { override fun <T> run(operation: () -> T): T = operation() }, { "" }, { error("unexpected query") })
    researchTools.register(research,{ enabled },{ false })
    val directory = WorkspaceSourcePages(temp, { it.canonicalFile }, {})
    research.register(WorkspaceReadTool({ ref, offset -> directory.page(ref, offset) },
        paper = { researchTools.paperSource({ enabled }, it) }, filePdf = directory::inspectPdf,
        imageEncoder = com.mindtravel.reduction.platform.desktopcommon.DesktopRasterImageEncoder()))
    val publicTools = ToolRegistry(research.tools)
    val request = JSONObject().put("id",paperId).put("page",2).toString()
    val page = publicTools.executeWithOutcome("read",request)
    check(page.receipts.single().ref == "https://arxiv.org/pdf/$paperId#page=2")
    check(publicTools.pictures("read").single().base64.isNotEmpty())
    val listed = publicTools.executeWithOutcome("read", """{"ref":"workspace/source"}""")
    val projectPdf = JSONObject(listed.text).getJSONArray("entries").objects().single { it.getString("name") == "chart.pdf" }
    val readProject = JSONObject().put("ref", projectPdf.getString("ref")).put("page", 2).put("view", "text")
    val workspacePage = publicTools.executeWithOutcome("read", readProject.toString())
    val revision = PaperOriginal.sha(file.readBytes())
    check(JSONObject(workspacePage.text).getString("text").contains("measured throughput"))
    check(workspacePage.receipts.single().let { it.revision == revision && it.ref.endsWith("/chart.pdf#page=2") })
    check(publicTools.executeWithOutcome("read",readProject.put("ref","workspace/source/path/../chart.pdf").toString()).receipts.isEmpty())
    check(publicTools.executeWithOutcome("read",readProject.put("ref","workspace/source/version/${"0".repeat(64)}/chart.pdf").toString()).receipts.isEmpty())
    enabled = false
    check(publicTools.executeWithOutcome("read",request).receipts.isEmpty())
    check(publicTools.executeWithOutcome("read","""{"card":"another workspace","page":1}""").receipts.isEmpty())

    val cards = testCards(File(temp,"pdf-reading-cards"))
    val card = CardTool(cards,CardFiles(DesktopRuntime.company, cards,File(temp,"exports")),AppSettings(),prompts=com.mindtravel.reduction.plugin.skill.PromptPack,libraryRoot=temp)
    val name = "QA/Document"
    val media = requireNotNull(cards.saveMedia(file.readBytes(),"pdf"))
    fun call(raw:JSONObject):String {
        val op=JSONObject(raw.toString())
        if ((op.has("comment") || op.has("note") || op.has("date")) && !op.has("revision")) op.put("revision",cards.lifecycleRevision(name))
        return card.execute(JSONObject().put("card",name).put("do",op).toString())
    }
    call(JSONObject().put("create","<html><body><p>Read the chart here.</p><section data-pdf-group=\"test\"><p data-pdf-version><a data-asset=\"a_$media\">Chart</a></p></section></body></html>"))
    val catalog = WorkspaceTools("fixture") {}
    catalog.register(WorkspaceReadTool({ ref, offset -> directory.page(ref, offset) }, attachment = card::pdfAttachment,
        imageEncoder = com.mindtravel.reduction.platform.desktopcommon.DesktopRasterImageEncoder()))
    val tool = ToolRegistry(catalog.tools)
    val args = JSONObject().put("card",name).put("page",2)
    val result = tool.executeWithOutcome("read",args.toString())
    check(result.receipts.size == 1) { "Expected one PDF page receipt: "+result.text }
    val receipt = result.receipts.single()
    check(receipt.ref == "media:$media#page=2" && receipt.revision == PaperOriginal.sha(file.readBytes()))
    val bitmap = ImageIO.read(Base64.getDecoder().decode(tool.pictures("read").single().base64).inputStream())
    check(bitmap.height > 2000 && bitmap.getRGB(bitmap.width/5,bitmap.height*3/4) == Color.BLUE.rgb)
    check(tool.pictures("read").isEmpty())
    check(JSONObject(tool.execute("read",args.put("view","text").toString())).getString("text").contains("measured throughput"))
    check(tool.executeWithOutcome("read",args.put("page",3).toString()).receipts.isEmpty())
    val comment = JSONObject().put("quote","the chart").put("comment","Check <units> & scale")
    call(comment)
    val commented = cards.document(name)!!
    call(comment)
    check(cards.document(name) == commented && Jsoup.parse(commented).selectFirst("[data-card-comment]")!!.text().contains("<units> & scale"))
    val note = JSONObject().put("pdf","media:$media").put("page",2).put("quote","Figure 1").put("comment","Blue column")
    call(note); call(note)
    val saved = Jsoup.parse(cards.document(name)!!).select("[data-pdf-group] > blockquote[data-pdf-note]").single()
    check(saved.selectFirst("a")!!.attr("data-page") == "2" && saved.selectFirst("p")!!.text() == "Blue column")
    println("PASS card PDF page image, text, source receipt, and anchored card and PDF comments")
}
