package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject

/**
 * Records one handover and starts personal's work for the original message. A work hands over
 * only once: the engine deduplicates the original trigger, so a second, different material
 * would start no new work and be lost. It is refused, and the worker is told to send everything
 * in one call.
 *
 * The record is written before personal is asked, and the process may stop between the two.
 * Sending the same material again therefore finishes the delivery instead of being refused:
 * the record is content addressed and the submit is idempotent, so the retry is the recovery.
 */
const val HANDED_OVER = "材料已交给 personal，卡片尚未写成。personal 会接着写，并在原对话里向用户报告结果。向用户汇报时只说材料已交出，不要说卡片已写好。"

class CardMaterialDelivery<S>(
    private val materials: CardMaterialHandover,
    private val nameOf: (S) -> String,
    private val submit: (S, AssistantMessageRef) -> AssistantIngressReceipt
) {
    fun deliver(source: S, reference: AssistantMessageRef, name: String, text: String): JSONObject {
        val sourceWorkspace = nameOf(source)
        val previous = materials.find(reference.libraryId, reference.messageId)
        val same = previous.singleOrNull()?.takeIf { it == materials.entry(reference.libraryId, reference.messageId, sourceWorkspace, name, text) }
        if (previous.isNotEmpty() && same == null) throw ToolProblem("invalid_arguments",
            "这次工作已经交付过写卡材料（${previous.joinToString("、") { it.name }}）。同一个原消息只能交给 personal 一次：" +
                "请把所有卡片和更正放进同一次 card.handover 调用。")
        val entry = same ?: materials.record(reference.libraryId, reference.messageId, sourceWorkspace, name, text)
        val receipt = submit(source, reference)
        // For material personal was already asked about, "duplicate" is the earlier, interrupted attempt.
        val accepted = receipt.received == AssistantReceiveResult.stored ||
            same != null && receipt.received == AssistantReceiveResult.duplicate
        if (!accepted) {
            if (same == null) materials.discard(entry)
            throw ToolProblem("invalid_arguments",
                "这次原消息已经在 personal 中处理（${receipt.received.name}），写卡材料不能再作为一次新交付进入。" +
                    "请把所有材料放进同一次 card.handover 调用。")
        }
        // The receipt says how far this got: the card does not exist yet and personal reports it itself.
        return JSONObject().put("status", "material").put("name", entry.name).put("sha256", entry.sha256)
            .put("sourceWorkspace", entry.sourceWorkspace).put("messageId", entry.messageId)
            .put("cardWritten", false).put("next", HANDED_OVER)
    }
}
