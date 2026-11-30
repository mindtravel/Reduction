package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.harness.delivery.OriginalDeliveryContract
import org.json.JSONArray
import org.json.JSONObject

internal object WorkspaceTicketProtocol {
    const val VERSION = "workspace/1"

    fun requireCurrent(ticket: JSONObject) {
        require(ticket.optString("protocol") == VERSION) { "此任务使用旧执行协议，请重新交办" }
    }

    /** Read frozen user inputs only. A Chief plan or a Staff reply is never an input here. */
    fun originalDelivery(ticket: JSONObject, declared: JSONObject? = null): OriginalDeliveryContract {
        ticket.optJSONObject("deliveryContract")?.let { return OriginalDeliveryContract.fromJson(it) }
        val sources = (ticket.optJSONArray("sources") ?: JSONArray()).objects().filterNot { it.has("reportProject") }
            .map { OriginalDeliveryContract.Source(it.getString("path"), it.getString("text")) }.toMutableList()
        val workOrder = ticket.optJSONObject("workOrder")
        if (workOrder != null) {
            sources += OriginalDeliveryContract.Source("workOrder", "交付 " + workOrder.optString("deliverable") +
                "\n" + workOrder.optString("acceptance"))
        }
        return OriginalDeliveryContract.extract(ticket.getString("goal"), sources, declared)
    }

    fun intent(project: String, root: String, goal: String, files: List<String>, parent: String,
               reports: List<JSONObject>, orderTitle: String, handoff: JSONObject?,
               selected: List<SelectedMaterial>, paper: String?, skill: String, usePersonalCards: Boolean = false,
               declaredContractHash: String = ""): String {
        val fields = JSONArray(listOf(VERSION, project, root, goal.replace(Regex("\\s+"), " "), JSONArray(files)))
        if (declaredContractHash.isNotEmpty()) fields.put(JSONObject().put("deliveryContract", declaredContractHash))
        if (usePersonalCards) fields.put(JSONObject().put("usePersonalCards",true))
        if (parent.isNotBlank()) fields.put(JSONObject().put("parentTicket", parent))
        if (reports.isNotEmpty()) fields.put(JSONArray(reports.map {
            JSONArray(listOf(it.getString("reportScope"), it.getString("reportTicket"), it.getString("sha256")))
        }))
        if (orderTitle.isNotBlank() && orderTitle != goal) fields.put(JSONObject().put("orderTitle", orderTitle))
        if (handoff != null && handoff.length() > 0) fields.put(handoff)
        if (selected.isNotEmpty()) fields.put(JSONArray(selected.map { it.json() }))
        if (paper != null) fields.put(paper)
        if (skill.isNotBlank()) fields.put(skill)
        return StaffDeliveries.digest(fields.toString().toByteArray(Charsets.UTF_8))
    }

    /** Recreate the intake identity from the frozen inputs of a reviewed whole-order delivery. */
    fun reviewedIntent(ticket: JSONObject): String {
        val sources = (ticket.optJSONArray("sources") ?: JSONArray()).objects()
        val selected = ticket.optJSONArray("materials")?.let { SelectedMaterial.parse(it) }.orEmpty()
        val direct = ticket.optJSONObject("toolCall")
        val paper = if (direct?.optString("name") == "arxiv_pdf") direct.getJSONObject("arguments").getString("id") else null
        return intent(ticket.getString("project"), ticket.getString("root"), ticket.getString("goal"),
            sources.filterNot { it.has("reportProject") }.map { it.getString("path") }, ticket.optString("parentTicket"),
            sources.filter { it.has("reportProject") }, ticket.getJSONObject("workOrder").getString("title"),
            ticket.optJSONObject("handoff"), selected, paper, ticket.optString("skill"), ticket.optBoolean("usePersonalCards"), ticket.optString("declaredContractHash"))
    }

    fun dispatchIntent(intent: String, ticket: JSONObject): String {
        val revision = ticket.optString("orderRevision").ifBlank { ticket.optString("inputRevision") }
        return if (revision.isEmpty()) intent else "$intent/$revision"
    }
}
