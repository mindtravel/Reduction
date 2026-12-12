package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.CardEffect
import com.mindtravel.reduction.runtime.api.card.cardOperation
import org.json.JSONObject

data class WorkspaceToolEffect(
    val needsReconciliation: Boolean,
    val cardAction: CardAction? = null,
    val cardOperation: JSONObject? = null,
    val cardTarget: WorkspaceCardTarget? = null
) {
    companion object {
        val UNKNOWN = WorkspaceToolEffect(needsReconciliation = true)
        val REPEATABLE = WorkspaceToolEffect(needsReconciliation = false)

        fun card(arguments: JSONObject): WorkspaceToolEffect {
            val operation = cardOperation(arguments)
            val action = operation?.let(CardAction::decode) ?: CardAction.SOURCE
            return WorkspaceToolEffect(action.effect in setOf(CardEffect.EDIT, CardEffect.EXPORT), action, operation)
        }
    }
}
