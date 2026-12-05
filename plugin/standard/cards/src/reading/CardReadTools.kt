package com.mindtravel.reduction.plugin.standard.cards.reading

import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest

/** Shared read surface. The host supplies the library and checks its current scope. */
class CardReadTools(
    openCards: () -> CardRepository,
    private val checkAccess: () -> Unit = {},
    private val mayRead: (String) -> Boolean = { true }
) {
    private val cards by lazy(openCards)

    companion object {
        const val CARD_OWNERSHIP = "卡片用来总结和记录你说过的事。卡片由单独的 personal 工作区管理和维护，其他工作区和你自己的写卡需求都交给它。"
        val searchSpec = ToolSpec("search_cards", "按卡片 ID、名称或关键词查询卡片元数据。多个候选各有独立 ID，随后用 read_card 读取。" + CARD_OWNERSHIP, listOf(
            ToolParam("query", "卡片 ID、完整名称或标题、路径、用途中的关键词；空字符串列出可读卡片"),
            ToolParam("offset", "候选续页位置，首次为 0，后续使用 nextOffset", false, jsonType = JsonType.Integer)
        ))
        val readSpec = ToolSpec("read_card", "读取卡片正文。优先使用查询返回的 ID；名称或关键词有多个候选时返回选择列表。" + CARD_OWNERSHIP, listOf(
            ToolParam("card_ref", "卡片 ID、#card 链接、名称或关键词")
        ))
        val names = setOf(searchSpec.name, readSpec.name)
        private const val PAGE_SIZE = 40
    }

    fun tools(): List<ChatTool> = listOf(
        tool(searchSpec) { args ->
            val matches = candidates(args.getString("query"))
            ToolExecution(candidatePage(matches, offset(args), if (matches.isEmpty()) "not_found" else "matches").toString())
        },
        tool(readSpec) { args ->
            val reference = args.getString("card_ref").trim()
            require(reference.isNotEmpty()) { "请提供卡片 ID、名称或关键词" }
            val matches = candidates(reference)
            if (matches.size != 1) {
                ToolExecution(candidatePage(matches, 0, if (matches.isEmpty()) "not_found" else "choose").toString())
            } else {
                val snapshot = cards.readSnapshot(matches.single().id)
                    ?: return@tool ToolExecution(candidatePage(emptyList(), 0, "not_found").toString())
                val selected = snapshot.info
                if (!mayRead(selected.name)) throw ToolProblem("permission", "当前宿主没有这张卡片的读取权限")
                val text = snapshot.text
                val sha256 = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                val body = JSONObject().put("status", "found").put("card", metadata(selected)).put("text", text)
                    .put("revision", CardComponents.revision(text)).put("sha256", sha256)
                ToolExecution(body.toString(), receipts = listOf(ToolReceipt("source", href(selected.id), sha256)))
            }
        }
    )

    private fun candidates(raw: String): List<CardRepository.Info> {
        val reference = raw.trim()
        val matches = if (reference.startsWith("#card=")) {
            val id = cards.resolveLink(URLDecoder.decode(reference.removePrefix("#card="), "UTF-8"))
            if (id.isEmpty()) emptyList() else cards.findCards(id)
        } else cards.findCards(reference)
        return matches.filter { mayRead(it.name) }
    }

    private fun offset(args: JSONObject): Int {
        val value = args.opt("offset") ?: 0
        require(value is Int && value >= 0) { "offset 须为非负整数" }
        return value
    }

    private fun candidatePage(matches: List<CardRepository.Info>, offset: Int, status: String): JSONObject {
        require(offset <= matches.size) { "候选列表已变化，请从 offset=0 重新查询" }
        val end = minOf(matches.size.toLong(), offset.toLong() + PAGE_SIZE).toInt()
        return JSONObject().put("status", status).put("total", matches.size)
            .put("cards", JSONArray(matches.subList(offset, end).map(::metadata))).apply {
                if (end < matches.size) put("nextOffset", end)
            }
    }

    private fun metadata(card: CardRepository.Info) = JSONObject().put("id", card.id).put("name", card.name)
        .put("purpose", card.purpose).put("updatedAt", card.updatedAt).put("chars", card.chars).put("href", href(card.id))
        .apply { card.label?.let { put("label", it) } }

    private fun href(id: String) = "#card=" + URLEncoder.encode(id, "UTF-8").replace("+", "%20")

    private fun tool(declaration: ToolSpec, action: (JSONObject) -> ToolExecution): ChatTool = object : ChatTool {
        override val spec = declaration
        override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
        override fun executeWithOutcome(argumentsJson: String): ToolExecution {
            checkAccess()
            val args = JSONObject(argumentsJson)
            require(args.keySet().all { key -> key == "summary" || declaration.parameters.any { it.name == key } })
            val result = action(args)
            checkAccess()
            return result
        }
    }
}
