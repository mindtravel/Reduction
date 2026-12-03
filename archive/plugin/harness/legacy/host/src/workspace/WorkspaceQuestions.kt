package com.mindtravel.reduction.plugin.harness.legacy.host.workspace

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefOutcome
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.node.domain.QuestionWording

import com.mindtravel.reduction.plugin.harness.shared.QuestionPresentation

import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import org.json.JSONArray
import org.json.JSONObject

/** Shared desktop and phone view of the bound host ledgers. Reading it never runs a ticket. */
internal class WorkspaceQuestions(private val store: ChiefTickets, private val orders: WorkOrders) {
    /** User decisions are derived from the same versioned delivery as the task view, including old orders. */
    fun list(project:String?, bindings:List<Pair<String,String>>, includeSource:Boolean=false, includeOriginal:Boolean=false):JSONArray {
        val result=JSONArray()
        fun addChat(name: String, scope: String) = orders.pendingQuestions(name,scope).forEach { item ->
            QuestionPresentation.chat(item)
            result.put(item)
        }
        if(project.isNullOrEmpty())addChat("","")
        for ((name,scope) in bindings) {
            addChat(name,scope)
            executionQuestions(name,scope,store.summaries(name,scope),includeSource,includeOriginal) { _, question ->
                result.put(question)
            }
        }
        return result
    }

    fun executionQuestions(name: String, scope: String, tickets: JSONArray,
        includeSource: Boolean = false, includeOriginal: Boolean = false, includeContext: Boolean = true,
        emit: (JSONObject?, JSONObject) -> Unit) {
        val linked=(0 until tickets.length()).map(tickets::getJSONObject).filterNot { it.has("supersededBy") }.groupBy { it.optString("orderId") }
        val manualLinks=orders.membersByOrder().values.flatten().toSet()
        val archived=orders.archivedSources(name)
        val resolved by lazy { store.resolvedInputTickets(name,scope) }
        fun input(job: JSONObject?): String {
            if (job == null || !job.has("userQuestion") || job.getString("id") in resolved) return ""
            return ChiefOutcome.userQuestion(store.detail(job.getString("id")))
        }
        for (job in linked[""].orEmpty()) {
            val id=job.getString("id")
            val title=job.getString("goal")
            val prompt=input(job)
            if(prompt.isEmpty() || "chief/$id" in manualLinks)continue
            val version=StaffDeliveries.digest(JSONArray(listOf(name,scope,id,job.getLong("updated"),prompt)).toString().toByteArray())
            if (version in archived) continue
            val item=JSONObject().put("project",name).put("order",id).put("subject","chief").put("title",title)
                .put("version",version).put("kind","input").put("text",prompt).put("answered",orders.answer(version)!=null)
            if (includeContext) {
                val details=store.detail(id)
                item.put("context",details.optString("error").ifBlank { details.optString("summary") })
                QuestionPresentation.ticket(item,details)
            }
            emit(job,item)
        }
        for (order in orders.rows(name)) {
            val id=order.getString("id")
            val jobs=linked[id].orEmpty()
            val latest=jobs.maxByOrNull { it.getLong("updated") }
            if (!includeContext && latest?.has("userQuestion") != true) continue
            if(order.getString("status")=="已验收" || jobs.any { it.getString("status") in setOf("queued","running") })continue
            val title=order.getString("title")
            val delivery=store.orderDelivery(name,scope,id,title)
            if(delivery?.optJSONObject("review")?.optString("decision")=="accepted")continue
            val question=input(latest)
            val review=question.isEmpty() && delivery?.optBoolean("canReview")==true
            if (!review && question.isEmpty()) continue
            val evidence=orders.reviewEvidence(id,scope,null).getJSONArray("items").optJSONObject(0)
            val version=StaffDeliveries.digest(JSONArray(listOf(name,scope,id,delivery?.optString("revision").orEmpty(),
                latest?.optLong("updated") ?: 0,evidence?.optLong("at") ?: 0,review)).toString().toByteArray())
            if (version in archived) continue
            val kind=if(review)"review" else "input"
            val wording=orders.wording(version)?.takeIf { it.kind==kind }
            val reviewed = if (review) store.detail(delivery!!.getString("ticket")) else null
            val pending=JSONObject().put("project",name).put("order",id).put("title",title).put("version",version)
                .put("kind",kind)
                .put("text",wording?.text?.takeIf(String::isNotBlank) ?: if(review) {
                    val subject=reviewed!!.optString("reviewSubject")
                    QuestionWording.approval(subject) ?: "「$title」可以算完成了吗？"
                }else question)
            val displayedVersion=StaffDeliveries.digest(JSONArray(listOf(
                version,pending.getString("kind"),pending.getString("text"))).toString().toByteArray())
            pending.put("version",displayedVersion)
            if(includeSource || includeOriginal)pending.put("sourceVersion",version)
            if(pending.getString("kind")=="input")
                pending.put("answered",orders.answer(displayedVersion)!=null)
            if (!includeContext) {
                emit(latest,pending)
                continue
            }
            if(review) {
                val acceptance=orders.detail(name,id).getString("acceptance")
                pending.put("context",delivery!!.getString("summary")+"\n\n验收条件："+acceptance).put("ticket",delivery.getString("ticket"))
                    .put("revision",delivery.getString("revision"))
                QuestionPresentation.review(pending,delivery,reviewed!!,acceptance)
            } else {
                val execution=store.detail(latest!!.getString("id"))
                val reason=execution.takeIf { it.optString("status")=="paused" }?.optString("error")
                pending.put("context",reason?.takeIf(String::isNotBlank) ?: evidence?.optString("note")
                    ?: orders.detail(name,id).getString("deliverable"))
                QuestionPresentation.ticket(pending,execution)
            }
            val summary=latest?.let { execution ->
                if(delivery!=null && execution.getString("id")==delivery.getString("ticket"))return@let delivery.optString("summary")
                val record=store.detail(execution.getString("id"))
                record.optString("summary").ifBlank { record.optString("result").substringBefore("\n\n") }
            }.orEmpty()
            val evidenceText=evidence?.optString("note").orEmpty()
            val newerEvidence=evidence!=null && evidence.optLong("at")>(latest?.optLong("updated") ?: 0)
            pending.put("background",if(newerEvidence)evidenceText.ifBlank { summary } else summary.ifBlank { evidenceText })
            if(includeOriginal){
                if(question.isNotBlank())pending.put("originalQuestion",question)
                pending.put("requested",orders.detail(name,id).getString("deliverable"))
                if(evidence!=null)pending.put("latestNote",evidence.optString("note").take(1100))
                if(latest!=null){
                    val execution=store.detail(latest.getString("id"))
                    val nodes=execution.optJSONArray("nodes") ?: JSONArray()
                    pending.put("staffFindings",JSONArray((0 until nodes.length()).map { index->
                        nodes.getJSONObject(index).optString("output").take(1300)
                    }.takeLast(3)))
                }
            }
            emit(latest,pending)
        }
    }
}
