package com.mindtravel.reduction.checks.application.core.card

import com.mindtravel.reduction.data.storage.library.CardLifecycleException
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import org.json.JSONObject
import java.util.UUID

/** The editor's receipt-bearing write path for verifiers that used to call a shortcut. */
internal fun CardRepository.editorMove(reference: String, target: String, expectedRevision: String? = null): Boolean {
    if (isProgramCard(reference) || isProgramCard(target)) return false
    val id = resolve(reference)?.id?.value ?: return false
    val snapshot = JSONObject(cardEditorSnapshot(id))
    val request = JSONObject().put("scope", snapshot.getString("scope"))
        .put("operationId", UUID.randomUUID().toString())
        .put("action", "move").put("cardId", id)
        .put("revision", expectedRevision ?: snapshot.getString("revision")).put("path", target)
    return when (val status = JSONObject(submitCardWrite(request.toString())).getString("status")) {
        "moved" -> true
        "path_conflict", "not_found" -> false
        else -> throw CardLifecycleException(status, "卡片写入未完成：$status")
    }
}

internal fun CardRepository.editorDelete(reference: String, expectedRevision: String? = null): Boolean {
    if (isProgramCard(reference)) return false
    val id = resolve(reference)?.id?.value ?: return false
    val snapshot = JSONObject(cardEditorSnapshot(id))
    val request = JSONObject().put("scope", snapshot.getString("scope"))
        .put("operationId", UUID.randomUUID().toString())
        .put("action", "delete").put("cardId", id)
        .put("revision", expectedRevision ?: snapshot.getString("revision"))
    return when (val status = JSONObject(submitCardWrite(request.toString())).getString("status")) {
        "deleted" -> true
        "path_conflict", "not_found" -> false
        else -> throw CardLifecycleException(status, "卡片写入未完成：$status")
    }
}

internal fun CardRepository.editorRestore(trashId: String): Boolean {
    val request = JSONObject().put("scope", cardWriteScope())
        .put("operationId", UUID.randomUUID().toString())
        .put("action", "restore").put("trashId", trashId)
    return JSONObject(submitCardWrite(request.toString())).getString("status") == "restored"
}
