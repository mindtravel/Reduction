package com.mindtravel.reduction.harness.delivery

import com.mindtravel.reduction.harness.tasks.QuestionStore

/** Delivers a persisted task answer once, in the order authorization, identity, reception, receipt. */
class TaskAnswerDelivery(
    private val questions: QuestionStore,
    private val authorized: (QuestionStore.AnswerBinding) -> Boolean,
    private val receive: (message: String, note: String, deliveryId: String, session: String) -> Boolean
) {
    fun pendingDeliveries(): List<QuestionStore.AnswerDelivery> = questions.pendingDeliveries()

    fun isAuthorized(binding: QuestionStore.AnswerBinding): Boolean = authorized(binding)

    fun deliverAll() {
        pendingDeliveries().forEach { deliver(it) }
    }

    fun deliver(delivery: QuestionStore.AnswerDelivery): Boolean {
        if (!authorized(delivery.binding)) return false
        val deliveryId = "answer-${delivery.version}"
        val session = java.util.UUID.nameUUIDFromBytes(deliveryId.toByteArray(Charsets.UTF_8)).toString()
        if (!receive(delivery.message, delivery.note, deliveryId, session)) return false
        questions.finishDelivery(delivery.version)
        return true
    }
}
