package com.mindtravel.reduction.plugin.standard.cards

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.runtimeadapter.span
import org.json.JSONObject
import java.util.UUID

/** Records save-time editor facts without any card body text. */
fun recordCardEditDiagnostic(raw: String): Boolean {
    val request = runCatching { JSONObject(raw) }.getOrNull() ?: return false
    val type = request.optString("event")
    val save = type == "card.save" || type == "card.save.shrunk"
    val diverged = type == "card.save.diverged" || type == "card.open.diverged"
    if (!save && !diverged) return false
    val input = request.optJSONObject("data") ?: return false
    val allowed = if (save) setOf("composing", "rerendered", "baseRevision", "resultRevision",
        "lengthBefore", "lengthAfter", "explicitDelete")
        else setOf("screenLength", "savedLength", "blockCount", "firstDifferentBlock")
    if (input.keys().asSequence().any { it !in allowed }) return false
    val log = DiagnosticLog.current ?: return false
    val trace = log.span("card-edit-" + UUID.randomUUID(), "card.editor")
    trace.event("trace.started", JSONObject().put("profile", "system").put("profileVersion", 2)
        .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false)))
    val recorded = if (save) {
        val composing = input.opt("composing") as? Boolean ?: return false
        val rerendered = input.opt("rerendered") as? Boolean ?: return false
        val explicitDelete = input.opt("explicitDelete") as? Boolean ?: return false
        val baseRevision = input.opt("baseRevision") as? String ?: return false
        val resultRevision = input.opt("resultRevision") as? String ?: return false
        val lengthBefore = (input.opt("lengthBefore") as? Number)?.toInt() ?: return false
        val lengthAfter = (input.opt("lengthAfter") as? Number)?.toInt() ?: return false
        trace.event(type, JSONObject().put("composing", composing).put("rerendered", rerendered)
            .put("baseRevision", baseRevision).put("resultRevision", resultRevision)
            .put("lengthBefore", lengthBefore).put("lengthAfter", lengthAfter)
            .put("explicitDelete", explicitDelete)) != null
    } else {
        val screenLength = (input.opt("screenLength") as? Number)?.toInt() ?: return false
        val savedLength = (input.opt("savedLength") as? Number)?.toInt() ?: return false
        val blockCount = (input.opt("blockCount") as? Number)?.toInt() ?: return false
        val firstDifferentBlock = (input.opt("firstDifferentBlock") as? Number)?.toInt() ?: return false
        trace.event(type, JSONObject().put("screenLength", screenLength).put("savedLength", savedLength)
            .put("blockCount", blockCount).put("firstDifferentBlock", firstDifferentBlock)) != null
    }
    trace.event("trace.finished", JSONObject().put("result", "ok"))
    return recorded
}
