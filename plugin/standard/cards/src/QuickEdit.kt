package com.mindtravel.reduction.plugin.standard.cards

import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityResource
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import org.json.JSONArray
import org.json.JSONObject

/**
 * The conversation's small card change, made because the user asked in this message. Every change
 * of one message is one undo batch; the limits are checked here, not left to the model.
 * [pointer] is the message's pointer context ({cardId, ref?}); it fills in the block to change.
 */
class QuickEdit(private val cards: CardRepository, private val messageId: String, private val pointer: JSONObject?) : ChatTool {
    companion object {
        const val NAME = "quick_edit"
        const val MAX_CARDS = 3
        const val MAX_CHARS = 2000
        const val TODO_CARD = "待办"
        private const val OPEN = "☐ "
        private const val DONE = "☑ "
        const val TOO_LARGE = "这件事太大，请派任务"
        val spec = ToolSpec(NAME, "用户本轮要的小改动：改一块、追加一块、新建小卡、记或完成待办。最多 3 张卡、共 2000 字；超出会退回，改派任务。", listOf(
            ToolParam("changes", "每项 {do, card, ref, text}。do：edit｜add｜new｜todo｜done。edit 不给 ref 时改鼠标所指那块；todo/done 不给 card 时用「待办」卡。",
                jsonType = JsonType.Array, items = JsonType.Object)))

        /** The reply's "已改 · 撤销" entry when this message changed cards. */
        fun undo(cards: CardRepository, messageId: String): CardLinks.Undo? {
            val batch = cards.cardBatchId(CardRepository.messageBatchKey(messageId))
            if (cards.cardBatchJson(batch).isEmpty()) return null
            return CardLinks.batchUndo(batch)
        }
    }

    private data class Change(val action: String, val card: String, val ref: String?, val text: String)

    override val metadata = CapabilityMetadata(provider = CapabilityProvider.CARD, resources = setOf(CapabilityResource.PATHS))
    override val spec = QuickEdit.spec
    override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text

    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val changes = parse(JSONObject(argumentsJson).optJSONArray("changes") ?: throw ToolProblem("invalid_arguments", "需要 changes"))
        if (changes.map { it.card }.distinct().size > MAX_CARDS || changes.sumOf { it.text.length } > MAX_CHARS)
            throw ToolProblem("too_large", TOO_LARGE)
        val origin = CardRepository.WriteOrigin(from = CardRepository.messageBatchKey(messageId), userAsked = true,
            batchKey = CardRepository.messageBatchKey(messageId))
        val changed = cards.withChangeSource(CardChangeSource.assistant(), origin) {
            cards.batch { changes.map(::apply) }
        }
        val result = JSONObject().put("status", "saved").put("cards", JSONArray(changed.distinctBy { it.id }.map {
            JSONObject().put("cardId", it.id.value).put("path", it.path)
        }))
        return ToolExecution(result.toString())
    }

    private fun parse(rows: JSONArray): List<Change> {
        if (rows.length() == 0) throw ToolProblem("invalid_arguments", "changes 为空")
        if (rows.length() > MAX_CARDS * 4) throw ToolProblem("too_large", TOO_LARGE)
        return (0 until rows.length()).map { index ->
            val row = rows.optJSONObject(index) ?: throw ToolProblem("invalid_arguments", "每项需要对象")
            val action = row.optString("do")
            if (action !in setOf("edit", "add", "new", "todo", "done")) throw ToolProblem("invalid_arguments", "do 只能是 edit、add、new、todo、done")
            val text = row.optString("text").trim()
            if (text.isEmpty()) throw ToolProblem("invalid_arguments", "需要 text")
            val pointed = pointer?.optString("cardId").orEmpty()
            val card = row.optString("card").trim().ifEmpty {
                when (action) {
                    "todo", "done" -> TODO_CARD
                    "edit" -> pointed
                    else -> ""
                }
            }
            if (card.isEmpty()) throw ToolProblem("invalid_arguments", "需要 card")
            val ref = row.optString("ref").trim().ifEmpty { null }
                ?: pointer?.optString("ref")?.takeIf { action == "edit" && it.isNotEmpty() && sameCard(card, pointed) }
            if (action == "edit" && ref == null) throw ToolProblem("invalid_arguments", "edit 需要 ref，或用户正指着那一块")
            Change(action, card, ref, text)
        }
    }

    private fun sameCard(card: String, pointed: String) = pointed.isNotEmpty() &&
        (card == pointed || runCatching { cards.resolve(card)?.id?.value == pointed }.getOrDefault(false))

    private fun find(reference: String): Card? {
        if (cards.isProgramCard(reference)) throw ToolProblem("permission", "程序卡只读")
        return try { cards.resolve(reference) }
        catch (_: IllegalArgumentException) { throw ToolProblem("invalid_arguments", "卡名对应多张卡，请用卡片 ID") }
    }

    private fun component(source: String, cardId: String, change: JSONObject): String = try {
        CardComponents.apply(JSONObject().put("source", source).put("cardId", cardId).put("change", change)).getString("source")
    } catch (failure: IllegalArgumentException) {
        val message = failure.message.orEmpty()
        if (message.startsWith("stale_ref")) throw ToolProblem("version_conflict", "卡片在你看到之后被改过，请重新读取")
        throw ToolProblem("invalid_arguments", message.ifEmpty { "改动不符合卡片格式" })
    }

    private fun paragraph(text: String) = JSONObject().put("type", "text").put("text", text)

    private fun apply(change: Change): Card {
        val existing = find(change.card)
        if (change.action == "new" || existing == null && change.action == "todo") {
            if (existing != null) throw ToolProblem("path_conflict", "已有同名卡「${existing.path}」，请用 add")
            val name = CardRepository.cleanName(change.card) ?: throw ToolProblem("invalid_arguments", "卡名无效")
            val text = if (change.action == "todo") OPEN + change.text else change.text
            val id = cards.create(name, component("", "", paragraph(text)))
            return cards.cardTransaction { card(id) }!!
        }
        val row = existing ?: throw ToolProblem("not_found", "找不到卡片「${change.card}」")
        val source = CardDocument.from(row.document)
        val next = when (change.action) {
            "edit" -> component(source, row.id.value, JSONObject().put("ref", change.ref).put("text", change.text))
            "add" -> component(source, row.id.value, paragraph(change.text))
            "todo" -> component(source, row.id.value, paragraph(OPEN + change.text))
            else -> component(source, row.id.value, JSONObject().put("target", OPEN + change.text.removePrefix(OPEN))
                .put("text", DONE + change.text.removePrefix(OPEN)))
        }
        when (cards.writeRead(row.id.value, row.lifecycleRevision(), next)) {
            "saved" -> Unit
            "version_conflict" -> throw ToolProblem("version_conflict", "卡片刚被改过，请重新读取后再改")
            else -> throw ToolProblem("not_found", "卡片已不存在")
        }
        return cards.cardTransaction { card(row.id) }!!
    }
}
