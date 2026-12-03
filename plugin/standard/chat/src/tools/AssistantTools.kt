package com.mindtravel.reduction.plugin.standard.chat.tools

import com.mindtravel.reduction.runtime.loading.tool.ScopedAssistantTool
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import java.net.URLDecoder
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/** Model-visible workspace request tools. The host adapter owns dispatch and report protocols. */
class AssistantTools(
    private val workspaceTool: ChatTool,
    private val readNamedCard: (String) -> String?,
    private val mayReadCard: (String) -> Boolean,
    private val replyOrder: Pair<String, String>? = null
) {
    private val workspaceParameter = workspaceTool.spec.parameters.first { it.name == "project" }
    private val workspaces = workspaceParameter.choices
    private val delivered = linkedMapOf<String,String>()
    private val referenced = linkedMapOf<String,String>()
    private val reports = workspaceTool.spec.parameters.any { it.name == "reportPage" }

    companion object {
        val names = com.mindtravel.reduction.runtime.loading.tool.ConversationToolProtocol.names
    }

    private val transferParameter = if (workspaces.size > 1 && workspaceTool.spec.parameters.any { it.name == "sourceReports" })
        arrayOf(ToolParam("use_reply", "用另一工作区已交付的汇报制卡时填写其回复引用；workspace 必须选择具备目标卡交付权限的接收工作区，并遵守其精确卡名、动作和卡库范围。同工作区接续请把回复引用填入 workspace，省略 use_reply。", required = false))
        else emptyArray()

    fun tools(includeCardRead: Boolean = true): List<ChatTool> = listOf(
        function("send_request", "向工作区发送请求", ToolParam("workspace", "工作区（${workspaces.joinToString("、")}）；接续反馈可用回复引用。\n${workspaceParameter.description}"),
            ToolParam("message", "目标、限制和交付要求"), *transferParameter) { args ->
            val address = args.getString("workspace")
            val parent = if (address in workspaces) null else parseRef(address)
            val project = parent?.get(0) ?: address
            val message = args.getString("message").trim()
            require(message.isNotEmpty())
            val request = JSONObject().put("project", project).put("goal", message)
            if (parent != null) {
                require(parent[1].isNotEmpty())
                val previous = query(JSONObject().put("project", project).put("ticket", parent[1]))
                val order = previous.optString("orderTitle")
                if (order.isNotEmpty()) request.put("orderTitle", order)
                request.put("parentTicket", parent[1])
            } else if (replyOrder?.first == project) {
                request.put("orderTitle", replyOrder.second)
            }
            if (args.has("use_reply")) {
                val (source, ticket, version) = parseRef(args.getString("use_reply"))
                require(ticket.isNotEmpty()) { "请选择已交付汇报的回复引用" }
                require(source != project) {
                    "use_reply 只能引用另一工作区的已交付汇报。同工作区接续请把该回复引用填入 workspace，并省略 use_reply；" +
                        "跨工作区制卡请把 workspace 设为具备目标卡交付权限的接收工作区，use_reply 保留来源回复引用。\n${workspaceParameter.description}"
                }
                val revision = version.ifEmpty {
                    query(JSONObject().put("project",source).put("ticket",ticket).put("reportPage",0)).getString("revision")
                }
                request.put("sourceReports", JSONArray().put(JSONObject()
                    .put("project",source).put("ticket",ticket).put("revision",revision)))
            }
            val response = workspaceTool.executeWithOutcome(request.toString())
            if (response.status == ToolExecution.Status.FAILED) response else {
                val result = JSONObject(response.text)
                response.copy(text = receipt(project, result).toString())
            }
        },
        function("read_result", "读取工作区已提交的结果", ToolParam("reply_ref", "工作区名或上次返回的回复引用")) { args ->
            ToolExecution(readResult(args.getString("reply_ref")).toString())
        },
        function("read_card", "读取用户点名或工作区交付的卡片", ToolParam("card_ref", "卡名或卡片链接")) { args ->
            (workspaceTool as? ScopedAssistantTool)?.checkAccess()
            val ref = args.getString("card_ref")
            val name = if (ref.startsWith("#card=")) URLDecoder.decode(ref.removePrefix("#card="), "UTF-8") else ref
            require(name.isNotBlank() && (delivered.keys.any { URLDecoder.decode(it.removePrefix("#card="),"UTF-8") == name } || mayReadCard(name))) { "请指定用户点名或工作区已交付的卡片" }
            ToolExecution(readNamedCard(name) ?: error("找不到这张卡片"))
        }
    ).filter { includeCardRead || it.spec.name != "read_card" }

    private fun function(name: String, description: String, vararg parameters: ToolParam,
                         call: (JSONObject) -> ToolExecution): ChatTool = object : ChatTool {
        override val spec = ToolSpec(name, description, parameters.toList())
        override fun describe(argumentsJson: String) = description
        override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
        override fun executeWithOutcome(argumentsJson: String): ToolExecution {
            val args = JSONObject(argumentsJson)
            require(args.keys().asSequence().all { key -> parameters.any { it.name == key } })
            return call(args)
        }
    }

    private fun ref(project: String, ticket: String, version: String = "", page: Int = 0): String =
        listOf(project, ticket, version, page.toString()).joinToString("/") { URLEncoder.encode(it, "UTF-8") }

    private fun receipt(project: String, result: JSONObject): JSONObject {
        val out = JSONObject().put("reply_ref", ref(project, result.getString("ticket")))
        for (field in listOf("status", "result", "error", "awaitingNotification", "deliveryProgress")) {
            if (result.has(field)) out.put(field, result.get(field))
        }
        includeCards(result, out)
        return out
    }

    private fun includeCards(source: JSONObject, out: JSONObject) {
        fun project(field:String,output:String,targets:MutableMap<String,String>) {
            val rows = source.optJSONArray(field) ?: return
            val links = linkedSetOf<String>()
            for (i in 0 until rows.length()) {
                val card = rows.getJSONObject(i)
                val href = card.optString("href")
                if (href.startsWith("#card=") && href.length > 6) {
                    targets[href] = card.getString("title")
                    links += href
                }
            }
            out.put(output,JSONArray(links.toList()))
        }
        project("cardDeliveries","cards",delivered)
        project("cardReferences","cardReferences",referenced)
    }

    /** Preserve the model's wording and append each omitted target from this turn's actual receipts once. */
    fun completeReply(answer: String): String {
        if (delivered.isEmpty() && referenced.isEmpty()) return answer
        val markdown = com.mindtravel.reduction.runtime.chat.cards.CardLinkMarkdown
        val text = if (referenced.isEmpty()) answer else markdown.retainTargets(answer) { href ->
            href in delivered || href in referenced || runCatching { mayReadCard(URLDecoder.decode(href.removePrefix("#card="),"UTF-8")) }.getOrDefault(false)
        }
        val visible = text.substringBefore("【详情】")
        val included = markdown.targets(visible)
        val missing = (delivered + referenced).filterKeys { it !in included }
        if (missing.isEmpty()) return text
        val links = missing.entries.joinToString("\n\n") { (href,title) ->
            com.mindtravel.reduction.runtime.api.card.CardLinks.label(title,href)
        }
        val detail = text.removePrefix(visible)
        return listOf(visible.trimEnd(), links, detail).filter(String::isNotBlank).joinToString("\n\n")
    }

    private fun query(args: JSONObject): JSONObject {
        val result = workspaceTool.executeWithOutcome(args.toString())
        check(result.status == ToolExecution.Status.SUCCEEDED) { result.text }
        return JSONObject(result.text)
    }

    private fun parseRef(reference: String): List<String> {
        val parts = reference.split('/').map { URLDecoder.decode(it, "UTF-8") }
        require(parts.size == 4 && parts[0] in workspaces) { "请选择有效的回复引用" }
        return parts
    }

    private fun readResult(reference: String): JSONObject {
        val (project, ticket, version, index) = if (reference in workspaces) listOf(reference, "", "", "0") else parseRef(reference)
        val page = index.toInt()
        require(page >= 0)
        val args = JSONObject().put("project", project)
        if (ticket.isNotEmpty()) {
            args.put("ticket", ticket)
            val result = if (version.isEmpty() || !reports) {
                val state = query(args)
                val current = receipt(project, state)
                if (!reports || state.optString("status") !in setOf("done", "paused", "cancelled")) return current
                current
            } else JSONObject()
            val document = query(args.put("reportPage", page).put("revision", version))
            includeCards(document, result)
            val markdown = document.getString("markdown")
            val revision = document.getString("revision")
            result.put("reply_ref", ref(project, ticket, revision)).put("result", markdown)
            if (document.has("nextPage")) {
                result.put("next", ref(project, ticket, revision, document.getInt("nextPage")))
            } else {
                query(args.put("reportPage", 0).put("revision", revision).put("received", true))
            }
            return result
        }
        require(reports) { "请使用交需求时返回的回复引用" }
        val directory = query(args.put("reportPage", page).put("revision", version))
        val rows = directory.getJSONArray("reports")
        val entries = JSONArray()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            entries.put(JSONObject().put("title", row.getString("title")).put("summary", row.getString("summary"))
                .put("reply_ref", ref(project, row.getString("ticket"), row.getString("revision"))))
        }
        return JSONObject().put("replies", entries).apply {
            if (directory.has("nextPage")) put("next", ref(project, "", directory.getString("revision"), directory.getInt("nextPage")))
        }
    }
}
