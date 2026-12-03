package com.mindtravel.reduction.plugin.harness.legacy.host.cards

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot
import com.mindtravel.reduction.plugin.harness.shared.WorkspaceCardExchange

import com.mindtravel.reduction.runtime.api.text.TextPages

import com.mindtravel.reduction.runtime.api.CanonicalJson

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.mindtravel.reduction.runtime.api.io.installFrom

/** The ticket stores the receipt; the document lives in its versioned snapshot file. */
internal object CardDeliveries {
    fun listed(ticket: JSONObject, reference: String): JSONObject? = list(ticket).objects().singleOrNull {
        it.getString("id") == reference
    }

    fun markdownLink(card: JSONObject): String = com.mindtravel.reduction.runtime.api.card.CardLinks.label(
        card.getString("title"), card.optString("href"))

    fun record(folder:File, ticket: JSONObject, id: String, card: CardSnapshot?) {
        val byId=ticket.optJSONObject("deliveredCards") ?: JSONObject()
        require(card == null || card.cardId == id)
        if (card == null) byId.remove(id)
        if(card!=null) {
            val directory=File(folder,"cards")
            check(directory.isDirectory || directory.mkdirs())
            val file=File(directory,card.hash)
            if(!file.isFile) {
                val tmp=File.createTempFile("card-",".tmp",directory)
                try { tmp.writeText(card.document); file.installFrom(tmp) } finally { tmp.delete() }
            }
            val packageRevision = WorkspaceCardExchange.freezeDelivery(folder, card.toCard(), card.openOriginal)
            byId.put(card.cardId,card.receipt.put("packageRevision",packageRevision))
        }
        ticket.put("deliveredCards",byId)
    }

    fun released(row: JSONObject) = !row.optBoolean("pendingRelease")

    fun page(folder: File, ticket: JSONObject, args:JSONObject):JSONObject {
        val id=args.getString("deliveryCard")
        val revision=args.getString("revision")
        val page=args.get("cardPage")
        require(page is Int && page>=0 && revision.matches(Regex("[a-f0-9]{64}")))
        val saved=listed(ticket,id)
        require(saved != null && saved.optString("sha256")==revision) { "这次交付没有该版本的卡片" }
        val source=try { File(File(folder,"cards"),revision).readText() }
            catch (_:java.io.IOException) { error("无法读取这份卡片交付快照") }
        check(CanonicalJson.digest(source.toByteArray(Charsets.UTF_8))==revision) { "卡片交付快照校验失败" }
        val pages=TextPages(source)
        return JSONObject(saved.toString()).put("revision",revision).put("document",pages.read(page))
            .apply { if(page+1<pages.count)put("nextPage",page+1) }
    }

    fun list(ticket: JSONObject): JSONArray {
        val cards=ticket.optJSONObject("deliveredCards") ?: JSONObject()
        val entries=cards.keySet().associateWith(cards::getJSONObject).toMutableMap()
        val progress = ticket.optJSONObject("deliveryProgress")
        if (progress != null) {
            val fulfilled = progress.getJSONArray("fulfilled").objects().filter { it.optString("kind") == "card" }
            if (fulfilled.isNotEmpty() || progress.getJSONArray("missing").objects().any { it.optString("kind") == "card" }) {
                val verified = fulfilled.map { it.getJSONObject("receipt").getString("ref") }.toSet()
                entries.keys.retainAll(verified)
            }
        }
        return JSONArray(entries.values.filter(::released).sortedWith(compareBy({ it.getString("title") },{ it.getString("id") })))
    }
}
