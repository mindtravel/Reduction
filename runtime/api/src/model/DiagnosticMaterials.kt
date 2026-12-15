package com.mindtravel.reduction.runtime.api.model

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Source identities describe the actual assembly snapshot, never an inferred original document. */
object DiagnosticMaterials {
    fun digest(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    fun source(index: Int, message: ChatMessage, kind: String, id: String): JSONObject =
        source(index, digest(message.toJson().toString()), kind, id)

    fun source(index: Int, revision: String, kind: String, id: String): JSONObject = JSONObject()
        .put("messageIndex", index).put("source", kind).put("sourceId", id)
        .put("revision", revision).put("status", "observed")
        .put("revisionScope", "assembled_message")

    fun snapshot(messages: List<ChatMessage>, kind: String, id: String): JSONArray =
        JSONArray(messages.mapIndexed { index, message -> source(index, message, kind, "$id/$index") })
}
