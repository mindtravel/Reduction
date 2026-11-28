package com.mindtravel.reduction.harness.node

import com.mindtravel.reduction.model.chat.ChatGateway
import com.mindtravel.reduction.model.chat.ChatMessage
import com.mindtravel.reduction.model.chat.ChatRequest
import com.mindtravel.reduction.model.chat.ChatStreamEvent
import com.mindtravel.reduction.model.chat.Role
import com.mindtravel.reduction.model.chat.ToolLifetime
import com.mindtravel.reduction.model.chat.ToolRequirement
import com.mindtravel.reduction.model.chat.ModelFailure
import com.mindtravel.reduction.model.chat.ModelSession
import com.mindtravel.reduction.model.chat.openModelSession
import com.mindtravel.reduction.model.chat.toModelInput
import com.mindtravel.reduction.harness.loop.ModelResponseCollector
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Only a model reply can enter the legacy material paging protocol. */
class WorkspaceNodeReplies {
    private var clarified = false

    fun accept(model: ChatGateway, request: ChatRequest, text: String, canRead: Boolean): StaffResult {
        return when (val intent = pageIntent(text)) {
            PageIntent.Text -> StaffResult(text)
            is PageIntent.Read -> pendingPage(intent.request, text, canRead)
            PageIntent.Ambiguous -> clarify(model, request, text, canRead)
        }
    }

    private fun clarify(model: ChatGateway, request: ChatRequest, text: String, canRead: Boolean): StaffResult {
        val unresolved = StaffResult(text, "ambiguous_reply", "节点混合了正文与材料读取请求，尚未明确交付")
        if (clarified) return unresolved
        clarified = true
        val instruction = "［宿主通知］上一条回复中出现了正文与分页请求的歧义。只返回一个 JSON 对象。" +
            (if (canRead) "确需读取资料时只返回 readProtocol 规定的分页对象。" else "当前没有可继续分页的资料。") +
            "已经完成时返回 {\"status\":\"complete\",\"text\":\"实际交付正文\"}。" +
            "尚缺资料时返回 {\"status\":\"incomplete\",\"text\":\"已有发现及具体缺口\"}。" +
            "报告中的 JSON 示例请放在代码块或引用中。计划和行动说明不能充当交付正文。"
        val correction = request.copy(
            messages = request.messages + ChatMessage(Role.ASSISTANT, text) + ChatMessage(Role.USER, instruction),
            tools = emptyList(), requireTool = false
        )
        val form = replyObject(model, correction) ?: return unresolved
        val read = parsePage(form)
        if (read is PageIntent.Read) return pendingPage(read.request, text, canRead)
        return resultForm(form, "missing_evidence", "节点仍需补齐交付证据") ?: unresolved
    }

    private fun pendingPage(request: JSONObject, text: String, canRead: Boolean): StaffResult =
        if (canRead) StaffResult("", "reading", pageRequest = request)
        else StaffResult(text, "missing_evidence", "本节点没有可继续分页的材料")
}

/** A bounded workspace node can still deliver the result of its last tool batch. */
fun finishWorkspaceNode(model: ChatGateway, request: ChatRequest, limit: String): StaffResult {
    require(request.tools.isEmpty() && !request.requireTool)
    val instruction = ChatMessage(Role.USER,
        "［宿主通知］${limit}。依据全部已取得的回执核对本节点的交付要求。仅返回 JSON 对象：" +
        "证据足够时填写 {\"status\":\"complete\",\"text\":\"实际交付正文\"}。" +
        "仍需工具或证据时填写 {\"status\":\"incomplete\",\"text\":\"已有发现及具体缺口\"}。")
    val missing = StaffResult("", "round_limit", "$limit，未收到完整的节点交付")
    val form = replyObject(model, request.copy(messages = request.messages + instruction)) ?: return missing
    return resultForm(form, "round_limit", limit) ?: missing
}

private fun resultForm(form: JSONObject, incompleteReason: String, blocker: String): StaffResult? {
    if (form.keySet() != setOf("status", "text")) return null
    val text = (form.opt("text") as? String)?.takeIf { it.isNotBlank() && it.length <= 64000 } ?: return null
    if (pageIntent(text, clarifyFenced = false) !is PageIntent.Text) return null
    return when (form.opt("status")) {
        "complete" -> StaffResult(text)
        "incomplete" -> StaffResult(text, incompleteReason, "$blocker，${text.take(400)}")
        else -> null
    }
}

private fun replyObject(model: ChatGateway, request: ChatRequest): JSONObject? {
    fun collect(session: ModelSession): JSONObject? = try {
        val result = ModelResponseCollector.collect(session, request.toModelInput().copy(requirement = ToolRequirement.NONE))
        if (result.finishReason != "stop" || result.content.length > 6L * 64000 + 256) null else jsonObject(result.content.trim())
    } catch (_: ModelFailure) {
        null
    }
    val run = request.toolLifetime as? ToolLifetime.Run
    return if (run != null) collect(run.session(model, request)) else model.openModelSession(request).use(::collect)
}

private fun jsonObject(text: String, complete: Boolean = true): JSONObject? {
    if (!text.startsWith("{") || '\u0000' in text) return null
    val reader = JSONTokener(text)
    return try {
        (reader.nextValue() as? JSONObject)?.takeIf { !complete || reader.nextClean() == '\u0000' }
    } catch (_: JSONException) {
        null
    }
}

private sealed interface PageIntent {
    data object Text : PageIntent
    data object Ambiguous : PageIntent
    data class Read(val request: JSONObject) : PageIntent
}

private fun parsePage(form: JSONObject): PageIntent {
    if (!form.has("_read") && !form.has("_reads")) return PageIntent.Text
    val ref = form.opt("_read") as? String
    val offset = form.opt("offset") as? Int
    return if (!ref.isNullOrBlank() && offset != null && offset >= 0 &&
        form.keySet().all { it in setOf("_read", "offset", "notes") } &&
        (!form.has("notes") || form.opt("notes") is String)
    ) PageIntent.Read(form) else PageIntent.Ambiguous
}

private val readOpening = Regex("""^\{\s*"_reads?"\s*:""")
private val markdownFence = Regex("""^ {0,3}(~{3,}|\x60{3,})(.*)$""")

private fun pageIntent(reply: String, clarifyFenced: Boolean = true): PageIntent {
    val text = reply.trimEnd()
    val first = text.indexOfFirst { !it.isWhitespace() }
    if (first < 0) return PageIntent.Text
    val start = text.substring(first)
    if (!literalAt(text, first)) {
        jsonObject(start)?.let { return parsePage(it) }
        if (looksLikePage(start)) return PageIntent.Ambiguous
        if (clarifyFenced && fencedPage(start)) return PageIntent.Ambiguous
    }
    val tail = objectTail(text)
    if (tail > first && !literalAt(text, tail) && looksLikePage(text.substring(tail))) return PageIntent.Ambiguous
    return PageIntent.Text
}

private fun looksLikePage(text: String): Boolean = readOpening.containsMatchIn(text) ||
    jsonObject(text, complete = false)?.let { parsePage(it) != PageIntent.Text } == true

private fun fencedPage(text: String): Boolean {
    val lines = text.lines()
    if (lines.size < 3) return false
    val opening = markdownFence.matchEntire(lines.first()) ?: return false
    val closing = markdownFence.matchEntire(lines.last()) ?: return false
    return closesFence(closing, opening.groupValues[1]) &&
        looksLikePage(lines.subList(1, lines.lastIndex).joinToString("\n").trimStart())
}

private fun closesFence(candidate: MatchResult, opening: String): Boolean {
    val marker = candidate.groupValues[1]
    return marker[0] == opening[0] && marker.length >= opening.length && candidate.groupValues[2].isBlank()
}

private fun literalAt(text: String, offset: Int): Boolean {
    val prefix = text.substring(0, offset)
    val line = prefix.substringAfterLast('\n')
    if (line.startsWith("    ") || line.startsWith('\t') || line.trimStart().startsWith('>')) return true
    var fence = ""
    for (previous in prefix.lineSequence()) {
        val candidate = markdownFence.matchEntire(previous) ?: continue
        if (fence.isEmpty()) fence = candidate.groupValues[1]
        else if (closesFence(candidate, fence)) fence = ""
    }
    return fence.isNotEmpty()
}

private fun objectTail(text: String): Int {
    if (!text.endsWith('}')) return -1
    var depth = 0
    var string = false
    for (index in text.indices.reversed()) {
        when (text[index]) {
            '"' -> {
                var previous = index - 1
                while (previous >= 0 && text[previous] == '\\') previous--
                if ((index - 1 - previous) % 2 == 0) string = !string
            }
            '}' -> if (!string) depth++
            '{' -> if (!string && --depth == 0) return index
        }
    }
    return -1
}

