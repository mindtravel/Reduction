package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.card.CardWriteTarget

import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import org.json.JSONObject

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
        val saved = target.content
        require(!cards.isProgramCard(card)) { "程序生成的卡片只读" }
        val request = JSONObject().put("source", saved.orEmpty()).put("change", change)
            .put("cardId",target.cardId ?: card)
            .put("revision", args.optString("revision"))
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
            visit(change, 0)
            request.put("files", files)
        }
        val result = try { CardComponents.apply(request) } catch (e:com.mindtravel.reduction.plugin.standard.cards.format.CardTableProblem) {
            throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem(e.code, e.message.orEmpty())
        }
        val output = result.remove("source") as String
        if (result.optString("status") == "already_in_place" && cards.document(card) == output)
            return result.toString()
        val status = commit.save(cards,target,output)
        if (change.has("move") && status == "version_conflict") error("stale_ref：请重新读取组件目录")
        check(status == "saved") { "组件写入失败：$status" }
        if (change.has("move")) {
            check(cards.document(card) == output) { "卡片在保存后发生变化，请重新读取组件目录" }
            return result.toString()
        }
        return "已保存"
    }
}
