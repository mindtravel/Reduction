package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext

import org.json.JSONObject

internal fun verifyLongEvidenceRead() {
    verifyStaffFrozenReferences()
    val log = (1..8).joinToString("") { it.toString().repeat(4000) }
    val context = com.mindtravel.reduction.app.desktophost.host.TicketContext(100)
    val request = JSONObject().put("log",context.text("execution/log",log))
    val read = StringBuilder()
    var offset = 0
    val answer = context.complete(request) { prompt ->
        val pages = prompt.getJSONArray("pages")
        check((0 until pages.length()).sumOf { pages.getJSONObject(it).getString("text").length } <= 16000)
        if (pages.length() > 0) {
            val last = pages.getJSONObject(pages.length()-1)
            check(last.getInt("offset") == read.length)
            read.append(last.getString("text"))
        }
        if (offset < log.length) {
            val next = JSONObject().put("_read","execution/log").put("offset",offset)
            offset += 4000
            next.toString()
        } else "complete"
    }
    check(answer == "complete" && read.toString() == log)
    val offsets=listOf(3,113,3,4000)
    var step=0
    val reread=context.complete(request) { prompt ->
        val pages=prompt.getJSONArray("pages")
        if(step>0){
            val last=pages.getJSONObject(pages.length()-1)
            check(last.getInt("offset")==offsets[step-1])
            check(last.getString("text")==log.substring(offsets[step-1],offsets[step-1]+4000))
        }
        if(step==offsets.size) "checked" else JSONObject().put("_read","execution/log").put("offset",offsets[step++]).toString()
    }
    check(reread=="checked")
    context.register("workspace/index") { "[]" }
    var round = 0
    val fixed = context.complete(request, structuredRead = true) { page ->
        when (round++) {
            0 -> """{"_read":"workspace/report/0","offset":0}"""
            1 -> {
                check(page.getJSONObject("readError").getString("code") == "unknown_ref")
                """{"_read":"workspace/index","offset":0}"""
            }
            else -> {
                check(!page.has("readError") && page.getJSONArray("pages").getJSONObject(0).getString("text") == "[]")
                "corrected"
            }
        }
    }
    check(fixed == "corrected")
}

private fun verifyStaffFrozenReferences() {
    val context=com.mindtravel.reduction.app.desktophost.host.TicketContext(1200)
    val text="x".repeat(3999)+"🌠"+"y".repeat(12490)
    val short="frozen fixture"
    fun file(path:String, content:String)=JSONObject().put("path",path).put("text",content)
        .put("sha256",StaffDeliveries.digest(content.toByteArray()))
    val catalog=context.files(org.json.JSONArray().put(file("tests/probe.cs",text)).put(file("evidence/edge.json",short)))
    val first=catalog.getJSONObject(0)
    check(first.getJSONObject("text").getString("ref")=="file/0")
    val frozen=first.getString("ref")
    var cursor=0
    val joined=StringBuilder()
    while(true) {
        val page=context.workspacePage(frozen,cursor)
        check(page.getString("kind")=="frozen" && page.getString("sha256")==first.getString("sha256"))
        check(page.getInt("offset")==joined.length && page.getInt("chars")==text.length)
        joined.append(page.getString("text"))
        if (!page.has("nextOffset")) break
        cursor=page.getInt("nextOffset")
    }
    check(joined.toString()==text)
    check(context.workspacePage("file/0",4000).getString("text").startsWith("🌠"))
    check(context.workspacePage("file/0",16000).getString("text")==text.substring(16000))
    check(context.workspacePage("file/1",0).getString("text")==short)
    check(runCatching { context.workspacePage("file/1",short.length+1) }.isFailure)

    // The production history catalogue registers the scoped reader before issuing a shorthand.
    val body="# frozen report";val rev=StaffDeliveries.digest(body.toByteArray())
    val ticket="abc-123";val ref="workspace/report/$ticket/$rev"
    context.register(ref) { body }
    val alias=context.citeWorkspaceReport(ticket,rev)
    val report=context.workspacePage(alias,0)
    check(report.getString("ref")==ref && report.getString("sha256")==rev && report.getString("text")==body)
    check(runCatching { context.citeWorkspaceReport("other",rev) }.isFailure)
    context.workspaceText("order/parent/log","node event")
    check(context.workspacePage("order/parent/log",0).getString("text")=="node event")
    var privateReads=0
    context.registerRange("material/0",100) { _,_ -> privateReads++;error("personal data crossed the read tool") }
    context.register("internal/private") { privateReads++;error("private reader invoked") }
    context.text("private-other-role","z".repeat(2000))
    for (unissued in listOf("file/999","tests/probe.cs","../outside","order/foreign/report","material/0","internal/private","private-other-role")) {
        check(runCatching { context.workspacePage(unissued,0) }.exceptionOrNull() is IllegalArgumentException)
    }
    check(privateReads==0)
    check(runCatching { com.mindtravel.reduction.app.desktophost.host.TicketContext(100).workspacePage(frozen,0) }.isFailure)
    val damaged=com.mindtravel.reduction.app.desktophost.host.TicketContext(10)
    damaged.files(org.json.JSONArray().put(file("evidence","original").put("text","edited")))
    check(runCatching { damaged.workspacePage("file/0",0) }.isFailure)
    println("PASS Staff reads issued frozen file and history refs, immutable digest and Unicode pages; foreign and material refs denied")
}
