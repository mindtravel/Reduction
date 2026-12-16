package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.card.CardWriteTarget

import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.runtime.api.card.CARD_VERSION_CHANGED
import com.mindtravel.reduction.runtime.api.card.CARD_VERSION_REQUIRED
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import org.json.JSONObject

/** A body write is accepted only against the card version the caller read. */
internal fun requireCurrentRevision(addressedByRef: Boolean, requestedRevision: String, target: CardWriteTarget) {
    if (addressedByRef) {
        if (requestedRevision.isNotEmpty() && requestedRevision != target.revision)
            throw ToolProblem("version_conflict", CARD_VERSION_CHANGED)
    } else {
        if (requestedRevision.isBlank()) throw ToolProblem("invalid_arguments", CARD_VERSION_REQUIRED)
        if (requestedRevision != target.revision) throw ToolProblem("version_conflict", CARD_VERSION_CHANGED)
    }
}

/** Internal adapter. The registered card tool owns its single public schema and authorization. */
internal class CardBlocksTool(private val cards: CardRepository) {
    fun directory(source:String, id:String, version:String?):JSONObject =
        CardComponents.apply(JSONObject().put("source",source).put("cardId",id)).also {
            if (version!=null) it.put("revision",version).put("cardId",id)
        }
    fun execute(argumentsJson: String): String = execute(argumentsJson,null)

    internal fun execute(argumentsJson: String, commit: CardCommit?): String {
        val args = JSONObject(argumentsJson)
        val card = args.getString("card")
        if (!args.has("change")) {
            val row = cards.resolve(card)
            val source = row?.let { CardDocument.from(it.document) } ?: cards.document(card) ?: error("卡片不存在")
            return directory(source,row?.id?.value ?: card,row?.lifecycleRevision()).toString()
        }
        cards.agentEditable(card)
        val change = args.getJSONObject("change")
        val target = CardWriteTarget.read(cards,card,allowCreate=true)
        requireCurrentRevision(change.has("ref") || change.has("move") || change.has("at"), args.optString("revision"), target)
        val saved = target.content
        require(!cards.isProgramCard(card)) { "程序生成的卡片只读" }
        val applied = JSONObject(change.toString()).apply { remove("revision") }
        val request = JSONObject().put("source", saved.orEmpty()).put("change", applied)
            .put("cardId",target.cardId ?: card)
        run {
            val owned = cards.listAttachments(target.reference).associateBy { it.id.value }
            val legacy = cards.mediaIn(saved.orEmpty()).toSet()
            val files = JSONObject()
            fun visit(component: JSONObject, depth: Int) {
                require(depth <= 64) { "组件组嵌套过深" }
                when (component.optString("type")) {
                    "private" -> {
                        val children = component.getJSONArray("components")
                        for (index in 0 until children.length()) visit(children.getJSONObject(index), depth + 1)
                    }
                    "media" -> {
                        val id = component.getString("id")
                        val mime = owned[id]?.mediaType ?: run {
                            require(id in legacy && id.matches(Regex("m[0-9a-f]{12}\\.[a-z0-9]{2,5}"))) { "附件不在此卡片" }
                            val file = requireNotNull(cards.mediaFile(id)) { "附件不存在" }
                            java.nio.file.Files.probeContentType(file.toPath()).orEmpty()
                        }
                        files.put(id, mime)
                    }
                    "attachment" -> {
                        val supplied = component.getJSONObject("attachment")
                        val original = requireNotNull(owned[supplied.getString("id")]) { "附件不在此卡片" }
                        require(supplied.getString("name") == original.filename && supplied.getString("type") == original.mediaType) {
                            "附件名称或类型与本卡原件不一致"
                        }
                    }
                }
            }
            visit(applied, 0)
            request.put("files", files)
        }
        val result = try { CardComponents.apply(request) } catch (e:com.mindtravel.reduction.plugin.standard.cards.format.CardTableProblem) {
            throw ToolProblem(e.code, e.message.orEmpty())
        } catch (e: IllegalArgumentException) {
            if (e.message.orEmpty().contains("stale_ref")) throw ToolProblem("version_conflict", e.message.orEmpty())
            throw e
        }
        val output = result.remove("source") as String
        if (result.optString("status") == "already_in_place" && cards.document(card) == output)
            return result.toString()
        val status = commit.save(cards,target,output)
        if (change.has("move") && status == "version_conflict") throw ToolProblem("version_conflict", "stale_ref：$CARD_VERSION_CHANGED")
        if (status == "version_conflict") throw ToolProblem("version_conflict", CARD_VERSION_CHANGED)
        if (status != "saved") error("组件写入失败：$status")
        if (change.has("move")) {
            if (cards.document(card) != output) throw ToolProblem("version_conflict", CARD_VERSION_CHANGED)
            return result.toString()
        }
        return "已保存"
    }
}
