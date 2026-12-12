package com.mindtravel.reduction.runtime.api.materials

import org.json.JSONObject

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

    companion object {
        fun read(json: JSONObject): CardLifecycleReceipt {
            fun optional(key: String) = if (json.has(key)) json.getString(key) else null
            return CardLifecycleReceipt(json.getString("operationId"), json.getString("action"), CardId(json.getString("cardId")),
                optional("fromPath"), optional("toPath"), optional("beforeRevision"), optional("afterRevision"), optional("trashId"), optional("originalPath"))
        }
    }
}
