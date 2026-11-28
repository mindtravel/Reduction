package com.mindtravel.reduction.personal

import org.json.JSONArray
import org.json.JSONObject

/** Binds the stable ID, title, folder, document, purpose, timestamp and ordered original references. */
fun Card.lifecycleRevision(): String = PersonalWire.digest(JSONArray().put(id.value).put(PersonalWire.card(this)))

internal fun Card.fullPath(): String = if (folder.isEmpty()) title else "$folder/$title"

class CardLifecycleException(val code: String, message: String) : IllegalStateException(message)

data class TrashedCard(val trashId: String, val card: Card, val deletedAt: Long)
data class TrashedCardInfo(val trashId: String, val cardId: CardId, val path: String, val deletedAt: Long)

data class CardLifecycleReceipt(
    val operationId: String,
    val action: String,
    val cardId: CardId,
    val fromPath: String?,
    val toPath: String?,
    val beforeRevision: String?,
    val afterRevision: String?,
    val trashId: String?,
    val originalPath: String? = null
) {
    fun toJson(): JSONObject = JSONObject()
        .put("operationId", operationId).put("action", action).put("cardId", cardId.value)
        .put("fromPath", fromPath).put("toPath", toPath)
        .put("beforeRevision", beforeRevision).put("afterRevision", afterRevision).put("trashId", trashId).put("originalPath", originalPath)

    internal companion object {
        fun read(json: JSONObject): CardLifecycleReceipt {
            fun optional(key: String) = if (json.has(key)) json.getString(key) else null
            return CardLifecycleReceipt(json.getString("operationId"), json.getString("action"), CardId(json.getString("cardId")),
                optional("fromPath"), optional("toPath"), optional("beforeRevision"), optional("afterRevision"), optional("trashId"), optional("originalPath"))
        }
    }
}
