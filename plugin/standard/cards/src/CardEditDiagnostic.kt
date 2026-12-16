package com.mindtravel.reduction.plugin.standard.cards

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.runtimeadapter.span
import org.json.JSONObject
import java.util.UUID

/** Records save-time editor facts without any card body text. */
fun recordCardEditDiagnostic(raw: String): Boolean {
    val request = runCatching { JSONObject(raw) }.getOrNull() ?: return false
    val type = request.optString("event")
    if (type != "card.save" && type != "card.save.shrunk") return false
    val input = request.optJSONObject("data") ?: return false
    val allowed = setOf("composing", "rerendered", "baseRevision", "resultRevision",
        "lengthBefore", "lengthAfter", "explicitDelete")
    if (input.keys().asSequence().any { it !in allowed }) return false
    val composing = input.opt("composing") as? Boolean ?: return false
    val rerendered = input.opt("rerendered") as? Boolean ?: return false
    val explicitDelete = input.opt("explicitDelete") as? Boolean ?: return false
    val baseRevision = input.opt("baseRevision") as? String ?: return false
    val resultRevision = input.opt("resultRevision") as? String ?: return false
    val lengthBefore = (input.opt("lengthBefore") as? Number)?.toInt() ?: return false
    val lengthAfter = (input.opt("lengthAfter") as? Number)?.toInt() ?: return false
    val log = DiagnosticLog.current ?: return false
    val trace = log.span("card-edit-" + UUID.randomUUID(), "card.editor")
    trace.event("trace.started", JSONObject().put("profile", "system").put("profileVersion", 2)
        .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false)))
    val recorded = trace.event(type, JSONObject().put("composing", composing).put("rerendered", rerendered)
        .put("baseRevision", baseRevision).put("resultRevision", resultRevision)
        .put("lengthBefore", lengthBefore).put("lengthAfter", lengthAfter)
        .put("explicitDelete", explicitDelete)) != null
    trace.event("trace.finished", JSONObject().put("result", "ok"))
    return recorded
}
