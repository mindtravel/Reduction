package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantMessageRef
import org.json.JSONObject

/**
 * Records one handover and starts personal's work for the original message. Extracted from the
 * host so the ownership rule can be tested without a real installer, engine or model.
 */
class CardMaterialDelivery(
    private val materials: CardMaterialHandover,
    private val submit: (AssistantMessageRef) -> AssistantIngressReceipt
) {
    fun deliver(sourceWorkspace: String, reference: AssistantMessageRef, name: String, text: String): JSONObject {
        val entry = materials.record(reference.libraryId, reference.messageId, sourceWorkspace, name, text)
        submit(reference)
        return JSONObject().put("status", "material").put("name", entry.name).put("sha256", entry.sha256)
            .put("sourceWorkspace", entry.sourceWorkspace).put("messageId", entry.messageId)
    }
}
