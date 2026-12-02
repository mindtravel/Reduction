package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ToolLifetime

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefSubmissionException
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefResponseTools
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefDelivery
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefOutcome

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.WorkspaceNodeReplies
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.StaffResult

import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

internal fun verifyChiefResponses() {
    verifyLastWorkspaceToolBatch()
    val outer = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            check(request.toolLifetime is ToolLifetime.Run)
            // Each independent fixture stage owns its own session; a borrowed run pins one gateway.
            verifyChiefResponsesWithinRun(request.copy(toolLifetime = ToolLifetime.Response))
            onEvent(ChatStreamEvent.Content("checked"))
            onEvent(ChatStreamEvent.Finished("stop"))
            onEvent(ChatStreamEvent.Done)
        }
    }
    var completed = false
    ChatSession(outer).run(ChatRequest("", "fixture", emptyList(), emptyList()), ToolRegistry(emptyList()), object : ChatCallbacks {
        override fun onToken(text: String) = Unit
        override fun onCompleted(text: String) { check(text == "checked"); completed = true }
        override fun onFailed(message: String): Unit = error(message)
        override fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean): Unit =
            error("Unexpected outer tool call: " + name)
        override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String): Unit =
            error("Unexpected outer tool result: " + name)
    })
    check(completed)
}

private fun verifyWorkspacePagingReplies(base: ChatRequest) {
    val page = """{"_read":"file/0","offset":0,"notes":"仍缺资料证据"}"""
    val mixed = "我先读取完整规格，再核对供应商公开样例。$page"
    val fence = "\u0060".repeat(3)
    val example = fence + "json\n" + page + "\n" + fence
    val report = "# 核对结果\n实际资料已核对。分页格式如下。\n$example"
    val toolReceipt = ChatMessage(Role.TOOL, "verified receipt", toolCallId = "completed-lookup")
    val request = ChatRequest("", "fixture", listOf(toolReceipt), listOf(ToolSpec("lookup", "fixture", emptyList())),
        requireTool = true, toolLifetime = base.toolLifetime)
    var corrections = 0
    val correctionTools = ToolRegistry(listOf(object : com.mindtravel.reduction.runtime.loading.tool.ChatTool {
        override val spec = request.tools.single()
        override fun execute(argumentsJson: String): String = "fixture lookup"
    }), declaration = { it })
    fun correction(response: String) = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            check(request.tools == correctionTools.specs() && !request.requireTool && request.toolLifetime is ToolLifetime.Run)
            check(request.messages.any { it.role == Role.ASSISTANT && it.content == mixed })
            check(request.messages.filter { it.role == Role.TOOL } == listOf(toolReceipt))
            corrections++
            onEvent(ChatStreamEvent.Content(response))
            onEvent(ChatStreamEvent.Finished("stop"))
            onEvent(ChatStreamEvent.Done)
        }
    }
    val replies = WorkspaceNodeReplies()
    var reads = 0
    var result = StaffResult("")
    val context = com.mindtravel.reduction.app.desktophost.host.TicketContext(3)
    val input = JSONObject().put("source", context.text("file/0", "fixture evidence"))
    fun accept(text: String, response: String = page, available: Boolean = true) =
        replies.accept(correction(response), request, text, available, correctionTools)
    context.complete(input) { prompt ->
        result = if (++reads == 1) {
            accept(mixed).also { check(it.stopReason == "reading" && it.text.isEmpty()) }
        } else {
            check(prompt.getJSONArray("pages").getJSONObject(0).getString("text") == "fixture evidence")
            accept(report)
        }
        result.pageRequest?.toString().orEmpty()
    }
    check(reads == 2 && corrections == 1 && result.stopReason == "returned" && result.text == report)

    val repeated = accept(mixed)
    check(repeated.stopReason == "ambiguous_reply" && repeated.pageRequest == null && corrections == 1)
    val noPage = accept(page, available = false)
    check(noPage.stopReason == "missing_evidence" && noPage.pageRequest == null && corrections == 1)
    for (literal in listOf(report, "核对结果有效。\n> $page", "核对结果有效。\n    $page", "核对结果有效。用 \u0060$page\u0060 引用。")) {
        val quoted = accept(literal)
        check(quoted.stopReason == "returned" && quoted.text == literal && quoted.pageRequest == null && corrections == 1)
    }
    val failure = WorkspaceNodeReplies().accept(correction(mixed), request, mixed, true, correctionTools)
    check(failure.stopReason == "ambiguous_reply" && failure.pageRequest == null)
    val stillMissing = WorkspaceNodeReplies().accept(correction("""{"status":"incomplete","text":"还缺供应商公开样例。"}"""), request, mixed, true, correctionTools)
    check(stillMissing.stopReason == "missing_evidence" && stillMissing.text == "还缺供应商公开样例。")
    val clarifiedReport = WorkspaceNodeReplies().accept(correction(JSONObject().put("status", "complete").put("text", report).toString()), request, mixed, true, correctionTools)
    check(clarifiedReport.stopReason == "returned" && clarifiedReport.text == report && clarifiedReport.pageRequest == null)
    println("PASS mixed staff paging is corrected once, incomplete plans never fulfill, quoted commands stay in reports")
}

private fun verifyLastWorkspaceToolBatch() {
    val base = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, "Read all material")), emptyList())
    var executions = 0
    var requests = 0
    var answer = ""
    val registry = ToolRegistry(listOf(object : com.mindtravel.reduction.runtime.loading.tool.ChatTool {
        override val spec = ToolSpec("lookup", "Read fixture", emptyList())
        override fun execute(argumentsJson: String) = "receipt-" + ++executions
    }))
    val gateway = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            requests++
            check(request.tools.any { it.name == "lookup" })
            check(request.messages.filter { it.role == Role.TOOL }.map { it.content } == (1..executions).map { "receipt-" + it })
            if (executions < 40) {
                onEvent(ChatStreamEvent.ToolCallDelta(0, "call-" + requests, "lookup", """{"summary":"Read fixture"}"""))
                onEvent(ChatStreamEvent.Finished("tool_calls"))
            } else {
                check(requests == 41)
                onEvent(ChatStreamEvent.Content("All forty receipts delivered"))
                onEvent(ChatStreamEvent.Finished("stop"))
            }
            onEvent(ChatStreamEvent.Done)
        }
    }
    ChatSession(gateway).run(base, registry, object : ChatCallbacks {
        override fun onToken(text: String) {}
        override fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean) {}
        override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String) {}
        override fun onCompleted(text: String) { answer = text }
        override fun onFailed(message: String) = error(message)
    })
    check(executions == 40 && requests == 41 && answer == "All forty receipts delivered")
}

private fun verifyChiefResponsesWithinRun(base: ChatRequest) {
    verifyChiefCardQueries(base)
    verifyWorkspacePagingReplies(base)
    verifyChiefStageSubmissions(base)
    val context = com.mindtravel.reduction.app.desktophost.host.TicketContext(3)
    val input = JSONObject().put("source", context.text("file/0", "source text"))
    var responseId = 0
    fun gateway(answer: (ChatRequest) -> Pair<String,String>) = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            check(request.requireTool && request.toolLifetime is ToolLifetime.Run)
            val (name, args) = answer(request)
            onEvent(ChatStreamEvent.ToolCallDelta(0, "call" + ++responseId, name, args.take(2)))
            onEvent(ChatStreamEvent.ToolCallDelta(0, null, null, args.drop(2)))
            onEvent(ChatStreamEvent.Finished("tool_calls"))
            onEvent(ChatStreamEvent.Done)
        }
    }
    check(runCatching { ChiefDelivery.parse("malformed report") }.isFailure)
    var rounds = 0
    val pages = context.reading(input, structuredRead = true)
    check(!pages.prompt().has("readProtocol"))
    val planApi = gateway { request ->
        check(request.tools.map { it.name } == listOf("submit_plan", "read_material"))
        if (++rounds == 1) "read_material" to """{"ref":"file/0"}"""
        else {
            val material = request.messages.single { it.role == Role.TOOL }
            check(JSONObject(material.content!!).getJSONObject("page").getString("text") == "source text")
            check(material.toolCallId == "call1")
            "submit_plan" to """{"nodes":[{"title":"A","task":"read","deliverables":[{"kind":"text","subject":"report"}]}]}"""
        }
    }
    val plan = ChiefResponseTools.request(planApi, base.copy(messages = listOf(ChatMessage(Role.USER, pages.prompt().toString()))),
        ChiefResponseTools.plan, pages.canRead, materials = pages)
    check(rounds == 2 && JSONObject(plan).getJSONArray("nodes").length() == 1)
    val api = gateway { request ->
        check(request.tools.map { it.name } == listOf("submit_report"))
        "submit_report" to """{"report":"已核对。"}"""
    }
    val report = ChiefDelivery.parse(ChiefResponseTools.request(api, base, ChiefResponseTools.report, false))
    check(report.report == "已核对。" && report.summary == report.report)
    val inputs = com.mindtravel.reduction.app.desktophost.host.TicketContext(1)
    val refs = JSONObject().put("x", inputs.text("f0", "abc")).put("y", inputs.text("f1", "def"))
    val reading = inputs.reading(refs, true)
    var reads = 0
    val multiple = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            if (reads++ == 0) {
                for (i in 0..1) onEvent(ChatStreamEvent.ToolCallDelta(i, "read$i", "read_material", """{"ref":"f$i"}"""))
            } else {
                val replies = request.messages.filter { it.role == Role.TOOL }
                check(replies.map { it.toolCallId } == listOf("read0", "read1"))
                check(replies.map { JSONObject(it.content!!).getJSONObject("page").getString("text") } == listOf("abc", "def"))
                onEvent(ChatStreamEvent.ToolCallDelta(0, "finished", "submit_report", """{"report":"complete"}"""))
            }
            onEvent(ChatStreamEvent.Finished("tool_calls"))
            onEvent(ChatStreamEvent.Done)
        }
    }
    ChiefResponseTools.request(multiple, base.copy(messages = listOf(ChatMessage(Role.USER, reading.prompt().toString()))),
        ChiefResponseTools.report, reading.canRead, materials = reading)
    check(reads == 2)
    // IDs and representation can differ when the model repeats the same logical submission.
    fun submitReports(vararg replies: String) = ChiefResponseTools.request(object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            replies.forEachIndexed { index, reply ->
                onEvent(ChatStreamEvent.ToolCallDelta(index, "report-$index", "submit_report", reply))
            }
            onEvent(ChatStreamEvent.Finished("tool_calls"))
            onEvent(ChatStreamEvent.Done)
        }
    }, base, ChiefResponseTools.report, false)
    val plainReport = """{"report":"# Status\nAll done."}"""
    val withDefaults = """{"summary":"All done.","report":"# Status\nAll done.","omissions":[],"reviewSubject":"","question":""}"""
    check(ChiefDelivery.parse(submitReports(plainReport, withDefaults)).report == "# Status\nAll done.")
    check(ChiefDelivery.parse(submitReports(withDefaults, plainReport)).summary == "All done.")
    for (conflict in listOf(
        """{"report":"different"}""",
        """{"report":"# Status\nAll done.","summary":"another summary"}""",
        """{"report":"# Status\nAll done.","question":"Approve?"}""",
        """{"report":"# Status\nAll done.","omissions":[{"node":"n1","kind":"text","subject":"missing"}]}"""
    )) {
        check(runCatching { submitReports(plainReport, conflict) }.exceptionOrNull() is ChiefSubmissionException)
    }
    val paused = JSONObject().put("status","paused").put("phase","等待用户答复")
        .put("error","每轮只接收一项主管交付，限 64000 字").put("nodes",org.json.JSONArray().put(JSONObject().put("status","done")))
    val outcome = ChiefOutcome.blocked(paused)
    check("汇总" in outcome.reason && "1 项" in outcome.reason && outcome.question.isEmpty())
    check(paused.getString("error") in outcome.reason)
    val retry = JSONObject().put("failureKind", "network_retries_exhausted").put("error", "Socket closed")
    retry.put("status","paused").put("userQuestion","连接仍然中断，要稍后再试一次吗？")
    check(ChiefOutcome.blocked(retry).question.isEmpty())
    retry.put("questionSource","chief")
    check(ChiefOutcome.blocked(retry).question == retry.getString("userQuestion"))
    retry.put("userQuestion","重试前，请提供哪份样本可以公开的书面确认。")
    check(ChiefOutcome.blocked(retry).question == retry.getString("userQuestion"))
    val broken = JSONObject().put("status","done").put("nodes",org.json.JSONArray().put(JSONObject()
        .put("status","done").put("output","No usable execution environment is available"))).put("questionSource","chief")
    broken.put("userQuestion","能帮忙恢复项目工作区，让我们可以查看设备吗？")
    check(ChiefOutcome.userQuestion(broken).isEmpty())
    for (text in listOf("能提供问题截图或原消息吗？","能否授权我在该工作区编辑这张卡？","能否提供可写工作区，并附原卡截图？")) {
        broken.put("userQuestion",text)
        check(ChiefOutcome.userQuestion(broken)==text)
    }
    val invalid = gateway { "read_material" to """{"ref":"unbound"}""" }
    check(runCatching { ChiefResponseTools.request(invalid, base, ChiefResponseTools.report, false) }.isFailure)
}


private fun verifyChiefCardQueries(base: ChatRequest) {
    val cardId = "00000000-0000-4000-8000-000000000071"
    var executions = 0
    fun reader() = ChiefResponseTools.BusinessTurn(ToolRegistry(listOf(object : com.mindtravel.reduction.runtime.loading.tool.ChatTool {
        override val spec = ToolSpec("search_cards", "Search card metadata", listOf(ToolParam("query", "Keyword")))
        override fun execute(argumentsJson: String): String {
            executions++
            check(JSONObject(argumentsJson).getString("query") == "需求")
            return JSONObject().put("id", cardId).put("marker", "CARD_QUERY_EVIDENCE").toString()
        }
    })))
    fun emit(onEvent: (ChatStreamEvent) -> Unit, id: String, name: String, args: String, index: Int = 0) {
        onEvent(ChatStreamEvent.ToolCallDelta(index, id, name, args))
    }
    fun plan(subject: String) = JSONObject().put("nodes", org.json.JSONArray().put(JSONObject()
        .put("title", "核对卡片").put("task", "读取已确认的卡片")
        .put("deliverables", org.json.JSONArray().put(JSONObject().put("kind", "card").put("subject", subject))))).toString()
    fun containsReceipt(request: ChatRequest) = request.messages.any {
        it.role == Role.TOOL && it.toolCallId == "card-query" && it.content?.contains("CARD_QUERY_EVIDENCE") == true
    }
    val trace = org.json.JSONArray()
    fun observe(event: String, state: String) { trace.put(JSONObject().put("event", event).put("state", state)) }
    val reads = reader()
    val context = com.mindtravel.reduction.app.desktophost.host.TicketContext(1)
    val input = JSONObject().put("source", context.text("file/0", "MATERIAL_EVIDENCE"))
    var round = 0
    val pages = context.reading(input, structuredRead = true)
    val original = pages.prompt().toString()
    val gateway = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            check(request.messages.first { it.role == Role.USER }.content == original)
            when (round++) {
                0 -> {
                    check(request.tools.any { it.name == "search_cards" })
                    observe("CQ01", "Querying")
                    emit(onEvent, "card-query", "search_cards", """{"query":"需求"}""")
                    emit(onEvent, "early-plan", "submit_plan", plan(cardId), 1)
                }
                1 -> {
                    check(executions == 1 && containsReceipt(request))
                    val deferred = request.messages.single { it.role == Role.TOOL && it.toolCallId == "early-plan" }
                    check(JSONObject(deferred.content!!).getString("status") == "deferred")
                    observe("CQ02", "Located")
                    emit(onEvent, "material", "read_material", """{"ref":"file/0"}""")
                }
                2 -> {
                    check(containsReceipt(request))
                    val actual = request.messages.single { it.role == Role.TOOL && it.toolCallId == "material" }
                    check(JSONObject(actual.content!!).getJSONObject("page").getString("text") == "MATERIAL_EVIDENCE")
                    observe("CQ03", "Located")
                    emit(onEvent, "bad-plan", "submit_plan", plan(""))
                }
                3 -> {
                    check(containsReceipt(request))
                    check(JSONObject(request.messages.last { it.role == Role.USER }.content!!).has("submissionError"))
                    val refused = request.messages.single { it.role == Role.TOOL && it.toolCallId == "bad-plan" }
                    check(JSONObject(refused.content!!).getString("status") == "error")
                    observe("CQ03", "Located")
                    emit(onEvent, "plan", "submit_plan", plan(cardId))
                }
                else -> error("Unexpected Chief query round")
            }
            onEvent(ChatStreamEvent.Finished("tool_calls"))
            onEvent(ChatStreamEvent.Done)
        }
    }
    val result = reads.use {
        ChiefResponseTools.request(gateway, base.copy(messages = listOf(ChatMessage(Role.USER, original))),
            ChiefResponseTools.plan, pages.canRead, reads, materials = pages, correctionLimit = 1) { submission ->
            check(submission.getJSONArray("nodes").getJSONObject(0).getJSONArray("deliverables").getJSONObject(0).getString("subject") == cardId)
        }
    }
    check(JSONObject(result).getJSONArray("nodes").length() == 1 && round == 4 && executions == 1)
    observe("CQ04", "Submitted")

    val continued = org.json.JSONArray()
    val unbounded = reader()
    var continuedRound = 0
    var continuedQueries = 0
    val actualReceiptIds = mutableListOf<String>()
    val continuingGateway = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            continuedRound++
            check(request.tools.any { it.name == "search_cards" })
            val receipts = request.messages.filter { it.role == Role.TOOL }
            check(receipts.size == continuedQueries)
            check(receipts.all { it.content!!.contains("CARD_QUERY_EVIDENCE") })
            if (continuedRound == 1) continued.put(JSONObject().put("event", "CQ01").put("state", "Querying"))
            else if (continuedRound == 2) continued.put(JSONObject().put("event", "CQ02").put("state", "Located"))
            else continued.put(JSONObject().put("event", "CQ05").put("state", "Located"))
            if (continuedQueries < 40) {
                emit(onEvent, "continued-" + ++continuedQueries, "search_cards", """{"query":"需求"}""")
            } else {
                actualReceiptIds += receipts.map { checkNotNull(it.toolCallId) }
                emit(onEvent, "final-plan", "submit_plan", plan(cardId))
            }
            onEvent(ChatStreamEvent.Finished("tool_calls")); onEvent(ChatStreamEvent.Done)
        }
    }
    unbounded.use { ChiefResponseTools.request(continuingGateway, base, ChiefResponseTools.plan, false, it) }
    check(executions == 41 && continuedRound == 41 && continuedQueries == 40)
    continued.put(JSONObject().put("event", "CQ06").put("state", "Submitted"))
    val evidence = JSONObject().put("traces", org.json.JSONArray().put(trace).put(continued))
        .put("preservedAcrossPages", true).put("preservedAfterCorrection", true)
        .put("continuedQueries", continuedQueries).put("actualReceiptIds", org.json.JSONArray(actualReceiptIds))
    System.getenv("REDUCTION_CHIEF_CARD_QUERY_EVIDENCE")?.takeIf(String::isNotBlank)?.let {
        java.io.File(it).writeText(evidence.toString())
    }
    println("PASS Chief actual card queries continue beyond twenty-four with receipts, paging, correction and explicit plan submission")

}

private fun verifyChiefStageSubmissions(base: ChatRequest) {
    val plan = """{"nodes":[{"title":"核对","task":"总结随单证据","deliverables":[{"kind":"text","subject":"摘要"}]}]}"""
    val report = """{"report":"已核对随单材料"}"""
    val read = "read_material" to """{"ref":"workspace/index"}"""
    val page = JSONObject("""{"goal":"员工仅使用随单证据","pages":[{"ref":"file/0","text":"已提供的证据"}]}""")
    fun emitCalls(emit: (ChatStreamEvent) -> Unit, items: List<Pair<String, String>>, prefix: String = "") {
        items.forEachIndexed { index, (name, args) -> emit(ChatStreamEvent.ToolCallDelta(index, prefix + "id$index", name, args)) }
        emit(ChatStreamEvent.Finished("tool_calls")); emit(ChatStreamEvent.Done)
    }
    for ((output, args) in listOf(ChiefResponseTools.plan to plan, ChiefResponseTools.report to report)) {
        val form = output.name to args
        var attempts = 0
        fun corrected(accept: Boolean): String {
            val context = com.mindtravel.reduction.app.desktophost.host.TicketContext(1).apply { register("workspace/index") { error("No read requested") } }
            val pages = context.reading(page, true)
            val original = pages.prompt().toString()
            val api = object : ChatGateway {
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                    check(request.messages.first { it.role == Role.USER }.content == original)
                    when (++attempts) {
                        1 -> check(request.tools.any { it.name == "read_material" })
                        2 -> {
                            check(request.tools.none { it.name == "read_material" })
                            val instruction = JSONObject(request.messages.last { it.role == Role.USER }.content!!)
                            check(!instruction.has("remainingReads") && request.tools.none { it.name == "read_material" } && output.name in instruction.getString("requestedCorrection"))
                            check(request.messages.any { it.role == Role.ASSISTANT && it.content == plan })
                        }
                        else -> error("Repeated stage correction")
                    }
                    if (attempts == 2 && accept) emitCalls(onEvent, listOf(form))
                    else {
                        onEvent(ChatStreamEvent.Content(plan))
                        onEvent(ChatStreamEvent.Finished("stop")); onEvent(ChatStreamEvent.Done)
                    }
                }
            }
            return ChiefResponseTools.request(api, base.copy(messages = listOf(ChatMessage(Role.USER, original))),
                output, pages.canRead, materials = pages, correctionLimit = 1)
        }
        check(JSONObject(corrected(true)).has(if (output == ChiefResponseTools.plan) "nodes" else "report"))
        check(attempts == 2 && page.getJSONArray("pages").length() == 1 && !page.has("submissionError"))
        attempts = 0
        check(runCatching { corrected(false) }.exceptionOrNull() is ChiefSubmissionException && attempts == 2)
        for (batch in listOf(listOf(read, form), listOf(form, read))) {
            var executions = 0
            var requests = 0
            val context = com.mindtravel.reduction.app.desktophost.host.TicketContext(1).apply { register("workspace/index") { executions++; "actual material" } }
            val pages = context.reading(page, true)
            val api = object : ChatGateway {
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                    if (requests++ == 0) emitCalls(onEvent, batch)
                    else {
                        check(requests == 2 && executions == 1)
                        val receipts = request.messages.filter { it.role == Role.TOOL }
                        val material = JSONObject(receipts[batch.indexOf(read)].content!!)
                        val deferred = JSONObject(receipts[batch.indexOf(form)].content!!)
                        check(material.getJSONObject("page").getString("text") == "actual material")
                        check(deferred.getString("status") == "deferred" && !deferred.toString().contains("actual material"))
                        emitCalls(onEvent, listOf(form), "accepted-")
                    }
                }
            }
            ChiefResponseTools.request(api, base.copy(messages = listOf(ChatMessage(Role.USER, pages.prompt().toString()))),
                output, pages.canRead, materials = pages)
            check(requests == 2 && executions == 1)
        }
    }
    val output = ChiefResponseTools.report
    val different = output.name to """{"report":"另一份结论"}"""
    for (batch in listOf(listOf(output.name to report, different), listOf(read, output.name to "{}"),
        listOf(output.name to report, "unavailable" to "{}"))) {
        val api = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = emitCalls(onEvent, batch)
        }
        check(runCatching { ChiefResponseTools.request(api, base, output, false) }.exceptionOrNull() is ChiefSubmissionException)
    }
}
