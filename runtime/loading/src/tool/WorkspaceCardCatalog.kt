package com.mindtravel.reduction.core.tool

import com.mindtravel.reduction.core.workflow.WorkspaceFilePolicy

import com.mindtravel.reduction.model.chat.ToolSpec
import org.json.JSONObject

/** The card owner projects the model declaration and validates each invocation against the live grant. */
interface WorkspaceCardAccess {
    fun declaration(spec: ToolSpec): ToolSpec
    fun enabled(): Boolean
    fun authorizeArguments(arguments: JSONObject)
}

/** Grants available to the task host for reading, editing and delivering individual cards. */
interface WorkspaceCardAuthorization : WorkspaceCardAccess, WorkspaceFilePolicy {
    val usePersonalCards: Boolean
    fun cardPermissions(): JSONObject
    fun requireRead(name: String)
    fun requireEdit(name: String)
    fun requireDelivery(name: String)
}

interface WorkspaceCardCatalog {
    fun registerCard(
        tool: ChatTool,
        policy: WorkspaceCardAccess,
        describe: (JSONObject) -> WorkspaceToolEffect = { WorkspaceToolEffect.card(it) },
        authorizeCard: (JSONObject) -> Unit = policy::authorizeArguments
    )
}

/** Normalizes a planned delivery against the current identities in the bound card library. */
fun interface WorkspaceCardPlan {
    fun normalizePlanSubject(item: JSONObject): Boolean
}
