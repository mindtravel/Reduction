package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.app.desktop.DesktopRuntime

import com.mindtravel.reduction.runtime.execution.StaffExecutionReceipt
import com.mindtravel.reduction.legacy.host.LegacyOrderEvidence
import com.mindtravel.reduction.legacy.host.TicketContext

import com.mindtravel.reduction.legacy.core.tools.AgentRuns
import com.mindtravel.reduction.legacy.core.tools.AgentWorkflow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun verifyLegacyOrderReads(temp:File) {
    val root=File(temp,"legacy-a").apply { mkdir() }.canonicalPath
    val other=File(temp,"legacy-b").apply { mkdir() }.canonicalPath
    val runs=testAgentRuns()
    val local=runs.add("one","a",root,"source task",projectId="alpha")
    val foreign=runs.add("two","b",other,"private other project",projectId="beta")
    val rebound=runs.add("three","b",other,"private old root",projectId="alpha")
    val progress=StaffExecutionReceipt.Progress(StaffExecutionReceipt.State.RUNNING,null,"",emptyList(),emptyList(),sourceEvents=listOf("retained stdout"))
    runs.events.observe(local.number,progress)
    val before=runs.events.next(local.number).toString()
    val ledger=com.mindtravel.reduction.app.desktop.LegacyOrderEvidence(runs,AgentWorkflow(), DesktopRuntime.company)
    val members=JSONArray(listOf(local,foreign,rebound).map {
        JSONObject().put("target","task/"+it.number).put("sourceProject",it.projectId)
    })
    val allowed=ledger.inventory("alpha",root,members)
    check(allowed.entries.single().attempts==listOf(local.number) && allowed.excluded==2)
    val context=com.mindtravel.reduction.app.desktop.TicketContext(12)
    val index=ledger.attach(allowed,"alpha",root,context)
    var step=0
    var record=""
    var log=""
    val result=context.complete(JSONObject().put("old",index)) { prompt ->
        val pages=prompt.getJSONArray("pages")
        when(step++){
            0 -> JSONObject().put("_read",index.getString("ref")).put("offset",0).toString()
            1 -> {
                val directory=JSONArray(pages.getJSONObject(0).getString("text"))
                val attempt=directory.getJSONObject(0).getJSONArray("attempts").getJSONObject(0)
                check(directory.length()==1 && !directory.toString().contains("private"))
                record=attempt.getString("record");log=attempt.getString("log")
                JSONObject().put("_read",record).put("offset",0).toString()
            }
            2 -> {
                check(pages.getJSONObject(pages.length()-1).getString("text").contains("source task"))
                JSONObject().put("_read",log).put("offset",0).toString()
            }
            else -> { check(pages.getJSONObject(pages.length()-1).getString("text").contains("retained stdout")); "complete" }
        }
    }
    check(result=="complete" && runs.events.next(local.number).toString()==before)
}
