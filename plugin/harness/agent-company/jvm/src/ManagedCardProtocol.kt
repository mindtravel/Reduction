package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.personal.CardLifecycleReceipt
import org.json.JSONObject

internal val cardLifecycleActions = CardAction.lifecycle.keys

internal fun fullCardPath(raw: String): String =
    CardRepository.cleanName(raw)?.takeIf { it == raw } ?: throw IllegalArgumentException("需要卡片规范全名（含目录）")

internal data class ManagedCardRequest(val action: String, val reference: String, val from: String?,
                                      val to: String?, val revision: String?, val trashId: String?) {
    // A lifecycle revision hashes the stable card id as well as its path and complete contents.
    // Using it here gives CLI id lookups and model path lookups the same replay key.
    fun identity(): JSONObject = JSONObject().put("action",action).put("to",to).put("revision",revision).put("trashId",trashId)

    companion object {
        fun parse(args: JSONObject, op: JSONObject): ManagedCardRequest? {
            val action = op.optString("action")
            if (action !in cardLifecycleActions) return null
            val fields = when (action) {
                "card.move" -> setOf("action","from","to","revision")
                "card.delete" -> setOf("action","from","revision")
                else -> setOf("action","from","to","trashId")
            }
            require(fields.containsAll(op.keySet())) { "动作含多余字段" }
            fun path(key: String) = if (op.has(key)) fullCardPath(op.getString(key)) else null
            val to = path("to")
            if (action == "card.move") require(to != null) { "移动需要目标完整卡名" }
            val reference = if (args.has("card")) args.getString("card") else ""
            val revision = if (action == "card.restore") null else op.getString("revision").also {
                require(reference.isNotBlank() && it.matches(Regex("[0-9a-f]{64}"))) { "先读取源卡的 id 和 lifecycleRevision" }
            }
            val trash = if (action == "card.restore") op.getString("trashId").also { require(it.isNotBlank()) } else null
            return ManagedCardRequest(action, reference, path("from"), to, revision, trash)
        }
    }
}

internal fun CardLifecycleReceipt.proof(sourcePath: String): JSONObject =
    toJson().put("action","card." + action).put("source",sourcePath)
