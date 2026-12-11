package com.mindtravel.reduction.checks.desktopwindows.support

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import org.json.JSONObject
import java.util.UUID

/** The editor's receipt-bearing write path, used by verifiers instead of a second shortcut. */
internal fun CardRepository.moveThroughEditor(reference: String, target: String): Boolean {
    val id = resolve(reference)?.id?.value ?: return false
    val snapshot = JSONObject(cardEditorSnapshot(id))
    val request = JSONObject().put("scope", snapshot.getString("scope"))
        .put("operationId", UUID.randomUUID().toString())
        .put("action", "move").put("cardId", id)
        .put("revision", snapshot.getString("revision")).put("path", target)
    return JSONObject(submitCardWrite(request.toString())).getString("status") == "moved"
}

internal fun CardRepository.deleteThroughEditor(reference: String): Boolean {
    val id = resolve(reference)?.id?.value ?: return false
    val snapshot = JSONObject(cardEditorSnapshot(id))
    val request = JSONObject().put("scope", snapshot.getString("scope"))
        .put("operationId", UUID.randomUUID().toString())
        .put("action", "delete").put("cardId", id)
        .put("revision", snapshot.getString("revision"))
    return JSONObject(submitCardWrite(request.toString())).getString("status") == "deleted"
}
