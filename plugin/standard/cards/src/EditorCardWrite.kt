package com.mindtravel.reduction.plugin.standard.cards

import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class EditorCardWrite(
    val scope: String, val operationId: String, val action: String, val cardId: CardId?,
    val trashId: String?, val revision: String?, val path: String?, val content: String?,
    val purpose: String?, val rejectExistingPath: Boolean
) {
    fun signature(): JSONArray = JSONArray(listOf(
        "card-editor-v1", scope, action, cardId?.value, trashId, revision, path, content, purpose, rejectExistingPath
    ))

    companion object {
        fun parse(raw: String): EditorCardWrite {
            val json = JSONObject(raw)
            fun optional(key: String): String? {
                if (!json.has(key)) return null
                return json.get(key) as? String ?: throw IllegalArgumentException("Invalid card write field: $key")
            }
            val scope = requireNotNull(optional("scope"))
            BlobHash(scope)
            val operationId = requireNotNull(optional("operationId"))
            require(UUID.fromString(operationId).toString() == operationId)
            val action = requireNotNull(optional("action"))
            val fields = setOf("scope", "operationId", "action") + when (action) {
                "create" -> setOf("path", "content", "purpose", "rejectExistingPath")
                "save" -> setOf("cardId", "revision", "content", "purpose", "path")
                "move" -> setOf("cardId", "revision", "path")
                "delete" -> setOf("cardId", "revision")
                "restore" -> setOf("trashId", "path")
                else -> throw IllegalArgumentException("Unknown card write")
            }
            require(json.keys().asSequence().all { it in fields })
            val id = optional("cardId")?.let(::CardId)
            val trashId = optional("trashId")
            val revision = optional("revision")
            val path = optional("path")
            val content = optional("content")
            val purpose = optional("purpose")
            val rejectExistingPath = if (json.has("rejectExistingPath")) {
                json.get("rejectExistingPath") as? Boolean ?: throw IllegalArgumentException("Invalid card path policy")
            } else false
            require(when (action) {
                "create" -> path != null && content != null
                "save" -> id != null && revision != null && content != null
                "move" -> id != null && revision != null && path != null
                "delete" -> id != null && revision != null
                else -> !trashId.isNullOrBlank() && trashId.length <= 256 && trashId.none(Char::isISOControl)
            })
            revision?.let(::BlobHash)
            return EditorCardWrite(scope, operationId, action, id, trashId, revision, path, content, purpose, rejectExistingPath)
        }
    }
}
