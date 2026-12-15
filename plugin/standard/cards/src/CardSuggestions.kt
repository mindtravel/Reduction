package com.mindtravel.reduction.plugin.standard.cards

import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.data.storage.library.CardSuggestion
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.SuggestionId
import org.json.JSONArray
import org.json.JSONObject

internal fun decodeSuggestion(row: JSONObject, cardId: CardId): CardSuggestion {
    fun bounded(key: String, range: IntRange): String = row.getString(key).also { require(it.length in range) }
    return CardSuggestion(SuggestionId(row.getString("id")),cardId,bounded("quote",1..2000),
        bounded("before",0..64),bounded("after",0..64),bounded("note",1..2000),
        row.optBoolean("resolved",false),row.optLong("updated",System.currentTimeMillis()))
}

class CardSuggestions(private val store: PersonalStore, private val cardId: (String)->CardId?) {
    fun list(card: String): JSONArray {
        val id = cardId(card) ?: return JSONArray()
        return JSONArray(store.suggestions()
            .filter { it.cardId == id && !it.resolved }.sortedBy { it.updated }.map { row ->
                JSONObject().put("id",row.id.value).put("card",row.cardId.value).put("quote",row.quote)
                    .put("before",row.before).put("after",row.after).put("note",row.note)
                    .put("resolved",row.resolved).put("updated",row.updated)
            })
    }
    fun add(card: String,args: JSONObject): String {
        val row = decodeSuggestion(args,requireNotNull(cardId(card)) { "这张卡不能加修改建议" }).copy(updated = System.currentTimeMillis(), resolved = false)
        store.transaction {
            requireNotNull(card(row.cardId))
            val previous = suggestion(row.id)
            if (previous == null) put(row)
            else require(previous.copy(updated=row.updated,resolved=false) == row)
        }
        return row.id.value
    }
    fun resolve(card: String,id: String): Boolean {
        val owner = cardId(card) ?: return false
        return store.transaction {
            val row = suggestion(SuggestionId(id)) ?: return@transaction false
            if(row.cardId != owner) return@transaction false
            if(!row.resolved) put(row.copy(resolved=true,updated=System.currentTimeMillis()))
            true
        }
    }
}
