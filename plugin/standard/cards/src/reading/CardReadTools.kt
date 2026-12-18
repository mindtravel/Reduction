package com.mindtravel.reduction.plugin.standard.cards.reading

import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ConversationToolProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.security.MessageDigest

/** Shared read surface. The host supplies the library and checks its current scope. */
class CardReadTools(
    openCards: () -> CardRepository,
    private val checkAccess: () -> Unit = {},
    private val mayRead: (String) -> Boolean = { true }
) {
    private val cards by lazy(openCards)

    companion object {
        /** What cards are for, as the assistant reads it on the tools it looks cards up with. */
        const val CARD_MEMORY = "卡片是你和用户共同的记忆：用户说过的事、做过的工作和结论都记在这里。回答前先查。"
        /** The same, as a workspace that may write cards reads it on the card tool. */
        const val CARD_WRITING = "卡片是用户的记忆。做完一件事，把做了什么、结论、成果在哪写成一张卡；用户要用卡片交付时，成果本身也写在卡里。"
        /** How the workspace that keeps the cards is described to whoever hands work to it. */
        const val CARD_WORKSPACE_ABOUT = "用户的个人信息和全部卡片都在这里。做完的事要记成卡片，把成果作为附件交到这里"
        val searchSpec = ToolSpec(ConversationToolProtocol.SEARCH_CARDS, "按卡片 ID、名称或关键词查卡，也搜正文；结果不含正文，正文命中附一小段原文。多个候选各有独立 ID，随后用 read_card 读取。" + CARD_MEMORY, listOf(
            ToolParam("query", "卡片 ID、完整名称或标题，或名称、用途、正文中的关键词；空字符串列出可读卡片"),
            ToolParam("offset", "候选续页位置，首次为 0，后续使用 nextOffset", false, jsonType = JsonType.Integer)
        ))
        val readSpec = ToolSpec(ConversationToolProtocol.READ_CARD, "读取卡片正文。优先使用查询返回的 ID；名称或关键词有多个候选时返回选择列表。" + CARD_MEMORY, listOf(
            ToolParam("card_ref", "卡片 ID、名称或关键词")
        ))
        val names = ConversationToolProtocol.cardReadNames
        private const val PAGE_SIZE = 40
    }

    fun tools(): List<ChatTool> = listOf(
        tool(searchSpec) { args ->
            val matches = candidates(args.getString("query"), body = true)
            ToolExecution(candidatePage(matches, offset(args), if (matches.isEmpty()) "not_found" else "matches").toString())
        },
        tool(readSpec) { args ->
            val reference = args.getString("card_ref").trim()
            require(reference.isNotEmpty()) { "请提供卡片 ID、名称或关键词" }
            val matches = candidates(reference)
            if (matches.isEmpty()) {
                val renamed = cards.renamedPathOf(reference)
                if (renamed != null) return@tool ToolExecution(JSONObject().put("status", "renamed")
                    .put("renamedTo", renamed).put("message", "卡片已改名为「$renamed」，请使用新名字或卡片 ID")
                    .put("total", 0).put("cards", JSONArray()).toString())
            }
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
                    .put("revision", snapshot.revision).put("sha256", sha256)
                ToolExecution(body.toString(), receipts = listOf(ToolReceipt("source", CardLinks.href(selected.id), sha256)))
            }
        }
    )

    private fun candidates(raw: String, body: Boolean = false): List<CardRepository.Info> {
        val reference = raw.trim()
        val matches = if (reference.startsWith("#card=")) {
            val id = cards.resolveLink(URLDecoder.decode(reference.removePrefix("#card="), "UTF-8"))
            if (id.isEmpty()) emptyList() else cards.findCards(id)
        } else cards.findCards(reference, body)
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
        .put("purpose", card.purpose).put("updatedAt", card.updatedAt).put("chars", card.chars)
        .apply { card.label?.let { put("label", it) }; card.snippet?.let { put("snippet", it) } }


    private fun tool(declaration: ToolSpec, action: (JSONObject) -> ToolExecution): ChatTool = object : ChatTool {
        override val metadata = CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.CARD,
            resources = setOf(CapabilityResource.PATHS))
        override val spec = declaration
        override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
        override fun executeWithOutcome(argumentsJson: String): ToolExecution {
            checkAccess()
            val args = JSONObject(argumentsJson)
            require(args.keys().asSequence().toSet().all { key -> key == "summary" || declaration.parameters.any { it.name == key } })
            val result = action(args)
            checkAccess()
            return result
        }
    }
}
