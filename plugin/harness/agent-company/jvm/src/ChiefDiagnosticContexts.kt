package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.diagnostics.DiagnosticContext
import org.json.JSONObject

/** A structural binding is observed before model/tool children use it as their causal parent. */
internal fun bindChiefDiagnosticContext(
    parent: DiagnosticContext?,
    component: String,
    kind: String,
    refs: JSONObject = JSONObject(),
    facts: JSONObject = JSONObject()
): DiagnosticContext? = parent?.child(component,refs)?.also { context ->
    context.event("task.context.bound",JSONObject(facts.toString()).put("kind",kind))
}
