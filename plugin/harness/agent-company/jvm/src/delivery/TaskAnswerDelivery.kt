package com.mindtravel.reduction.harness.delivery

import com.mindtravel.reduction.desktop.WorkOrders

/** Delivers a persisted task answer once, in the order authorization, identity, reception, receipt. */
class TaskAnswerDelivery(
    private val orders: WorkOrders,
    private val authorized: (WorkOrders.AnswerBinding) -> Boolean,
    private val receive: (message: String, note: String, deliveryId: String, session: String) -> Boolean
) {
    fun pendingDeliveries(): List<WorkOrders.AnswerDelivery> = orders.pendingDeliveries()

    fun isAuthorized(binding: WorkOrders.AnswerBinding): Boolean = authorized(binding)

    fun deliverAll() {
        pendingDeliveries().forEach { deliver(it) }
    }

    fun deliver(delivery: WorkOrders.AnswerDelivery): Boolean {
        if (!authorized(delivery.binding)) return false
        val deliveryId = "answer-${delivery.version}"
        val session = java.util.UUID.nameUUIDFromBytes(deliveryId.toByteArray(Charsets.UTF_8)).toString()
        if (!receive(delivery.message, delivery.note, deliveryId, session)) return false
        orders.finishDelivery(delivery.version)
        return true
    }
}
