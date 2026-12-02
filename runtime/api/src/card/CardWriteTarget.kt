package com.mindtravel.reduction.runtime.api.card

import org.json.JSONObject
import java.util.UUID

/** The identity and revision observed before an operation starts reading or transforming its source. */
data class CardWriteTarget(
    val scope: String, val cardId: String?, val path: String, val revision: String?, val source: String?,
    val operationId: String = UUID.randomUUID().toString()
) {
    val reference: String get() = cardId ?: path

    fun request(document: String, operation: String = operationId): String = JSONObject()
        .put("scope", scope).put("operationId", operation).put("content", document).apply {
            if (cardId == null) put("action", "create").put("path", path).put("rejectExistingPath", true)
            else put("action", "save").put("cardId", cardId).put("revision", requireNotNull(revision))
        }.toString()

    companion object
}
