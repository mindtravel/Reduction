package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONObject

/** A structural binding is observed before model/tool children use it as their causal parent. */
internal fun bindChiefDiagnosticContext(
    parent: DiagnosticSpan?,
    component: String,
    kind: String,
    refs: JSONObject = JSONObject(),
    facts: JSONObject = JSONObject()
): DiagnosticSpan? = parent?.child(component,refs)?.also { context ->
    context.event("task.context.bound",JSONObject(facts.toString()).put("kind",kind))
}
