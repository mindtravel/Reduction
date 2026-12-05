package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject

/**
 * Records one handover and starts personal's work for the original message. A work hands over
 * only once: the engine deduplicates the original trigger, so a second submit starts no new work
 * and its material would be lost. Refusing the second handover keeps the first material intact
 * and tells the worker to send everything (and any correction) in one call.
 */
class CardMaterialDelivery(
    private val materials: CardMaterialHandover,
    private val submit: (AssistantMessageRef) -> AssistantIngressReceipt
) {
    fun deliver(sourceWorkspace: String, reference: AssistantMessageRef, name: String, text: String): JSONObject {
        val previous = materials.find(reference.libraryId, reference.messageId)
        if (previous.isNotEmpty()) throw ToolProblem("invalid_arguments",
            "这次工作已经交付过写卡材料（${previous.joinToString("、") { it.name }}）。同一个原消息只能交给 personal 一次：" +
                "请把所有卡片和更正放进同一次 card.handover 调用。")
        val entry = materials.record(reference.libraryId, reference.messageId, sourceWorkspace, name, text)
        val receipt = submit(reference)
        if (receipt.received != AssistantReceiveResult.stored) {
            materials.discard(entry)
            throw ToolProblem("invalid_arguments",
                "这次原消息已经在 personal 中处理（${receipt.received.name}），写卡材料不能再作为一次新交付进入。" +
                    "请把所有材料放进同一次 card.handover 调用。")
        }
        return JSONObject().put("status", "material").put("name", entry.name).put("sha256", entry.sha256)
            .put("sourceWorkspace", entry.sourceWorkspace).put("messageId", entry.messageId)
    }
}
