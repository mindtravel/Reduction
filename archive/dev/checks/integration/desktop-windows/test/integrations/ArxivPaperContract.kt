package com.mindtravel.reduction.checks.desktopwindows.integrations

import com.mindtravel.reduction.runtime.workspace.PaperOriginal

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.runtime.workspace.TicketPaperArtifacts
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.plugin.tool.search.research.ArxivPaper

import com.mindtravel.reduction.data.storage.JdbcLedger

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import java.io.File

internal fun verifyPaperReceipt(temp: File) {
    check(PaperOriginal.identify("https://arxiv.org/pdf/hep-th/9901001v2.pdf") == "hep-th/9901001v2")
    check(PaperOriginal.identify("arXiv:1706.03762v7") == "1706.03762v7")
    for (invalid in listOf("https://example.com/abs/1706.03762", "../1706.03762", "1700.1234", "1706.03762?x")) {
        check(runCatching { PaperOriginal.identify(invalid) }.isFailure)
    }
    val history = org.jsoup.Jsoup.parse("""<meta name="citation_arxiv_id" content="1706.03762"><strong>[v20]</strong>
        <div class="submission-history"><strong><a>[v2]</a></strong><strong>[v10]</strong></div>""")
    check(ArxivPaper.latestFromAbstract("1706.03762",history)=="1706.03762v10")
    check(ArxivPaper.pin("arXiv:1706.03762v7")=="1706.03762v7")
    check(runCatching { ArxivPaper.latestFromAbstract("1706.03763",history) }.isFailure)
    history.select(".submission-history").remove()
    check(runCatching { ArxivPaper.latestFromAbstract("1706.03762",history) }.isFailure)
    val doc = org.jsoup.Jsoup.parse(CardDocument.fromMarkdown("# Hello\n\n<script>unsafe()</script>\n\n[a](javascript:alert)"))
    check(doc.select("h1").text() == "Hello" && doc.select("script, a[href^=javascript:]").isEmpty())
    val cards = testCards(File(temp,"paper-cards"))
    val file = File(temp,"original.pdf").apply { writeText("%PDF-1.7\nfixture\n%%EOF") }
    val sha = PaperOriginal.sha(file.readBytes())
    check(ArxivPaper.fetch("1706.03762v7", temp.toPath()) == sha)
    val cancelledFolder = File(temp, "cancelled-paper")
    val cancelled = CancelSignal().apply { cancel() }
    check(runCatching { ArxivPaper.fetch("1706.03762v7", cancelledFolder.toPath(), cancelled) }
        .exceptionOrNull() is java.util.concurrent.CancellationException)
    check(!cancelledFolder.exists())
    check(runCatching { ArxivPaper.approve(cards,"1706.03762",file.toPath(),"wrong") }.isFailure)
    val name = ArxivPaper.approve(cards,"1706.03762",file.toPath(),sha)
    check(ArxivPaper.approve(cards,"1706.03762",file.toPath(),sha) == name)
    val body = requireNotNull(cards.read(name))
    val media = cards.mediaIn(body).single()
    check(cards.mediaFile(media)!!.readBytes().contentEquals(file.readBytes()))
    check(cards.save(name, "user-edited"))
    check(runCatching { ArxivPaper.approve(cards,"1706.03762",file.toPath(),sha) }.isFailure)
    check(cards.read(name) == "user-edited")

    val folder = File(temp,"order-papers").apply { mkdirs() }
    val tickets = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder)
    JdbcLedger(File(folder,"tickets.sqlite3")).transaction { sql ->
        fun seed(ticket: String, order: String?, scope: String, paper: String, card: String? = null) {
            val receipt = org.json.JSONObject().put("arxivId",paper).put("pdfSha256",sha)
            if(card!=null)receipt.put("card",card)
            val body = org.json.JSONObject().put("id",ticket).put("project","fixture").put("root",scope).put("arxivId",paper)
                .put("papers",org.json.JSONArray().put(receipt)).put("goal",ticket).put("phase","done").put("nodes",org.json.JSONArray())
            if(order!=null)body.put("orderId",order)
            sql.execute("INSERT INTO ticket VALUES(?,?,?,?,?,?)",ticket,"fixture",ticket,"done","1",body.toString())
        }
        seed("saved-current",null,"scope","1706.03762v7","saved card")
        seed("repeat","order","scope","1706.03762v7")
        seed("different-version","order","scope","1706.03762v6")
        seed("other-root",null,"previous","1706.03762v5")
        seed("other-order","another","scope","1706.03762v4")
    }
    val papers = tickets.orderPapers("fixture","scope","order",listOf("saved-current","other-root","other-order"))
    check((0 until papers.length()).map { papers.getJSONObject(it).getString("id") }.toSet()==setOf("saved-current","different-version"))
    check(papers.getJSONObject(0).getString("card")=="saved card")
    // A saved primary PDF does not hide another PDF still waiting for approval.
    JdbcLedger(File(folder,"tickets.sqlite3")).transaction { sql ->
        val raw = sql.rows("SELECT body FROM ticket WHERE id='saved-current'").single().single()
        val ticket = org.json.JSONObject(raw)
        ticket.getJSONArray("papers").put(org.json.JSONObject().put("arxivId","2310.06825v1").put("pdfSha256",sha))
        sql.execute("UPDATE ticket SET body=? WHERE id='saved-current'",ticket.toString())
    }
    val summaries = tickets.summaries("fixture","scope")
    check((0 until summaries.length()).map(summaries::getJSONObject)
        .single { it.getString("id") == "saved-current" }.getBoolean("awaitingApproval"))

    val old = org.json.JSONObject().put("arxivId","1706.03762v7").put("pdfSha256",sha).put("card","historical saved card")
    val before = old.toString()
    check(runCatching { TicketPaperArtifacts.list(old) }.isFailure)
    check(old.toString() == before)
    check(TicketPaperArtifacts.list(org.json.JSONObject().put("arxivId","1706.03762v7")).isEmpty())
    check(runCatching { TicketPaperArtifacts.list(org.json.JSONObject().put("papers","not an array")) }.isFailure)
    JdbcLedger(File(folder,"tickets.sqlite3")).transaction {
        it.execute("INSERT INTO ticket VALUES('unconverted','fixture','unconverted','done',1,?)",before)
    }
    check(runCatching { com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder) }.exceptionOrNull()?.message?.contains("旧论文回执") == true)
    JdbcLedger(File(folder,"tickets.sqlite3")).transaction {
        check(it.rows("SELECT body FROM ticket WHERE id='unconverted'").single().single() == before)
    }

}
