package com.mindtravel.reduction.plugin.harness.legacy.host.staff


import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext
import com.mindtravel.reduction.runtime.chat.diagnostics.TurnReplay
import com.mindtravel.reduction.plugin.harness.legacy.core.ActivityTarget
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentActivity
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.plugin.harness.legacy.core.TaskList
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Path

/** An order's membership locates records. The recorded project and directory independently authorize reads. */
class LegacyOrderEvidence(private val runs:AgentRuns,private val workflow:AgentWorkflow, private val localPath: (String) -> java.io.File) {
    data class Entry(val title:String,val attempts:List<Int>)
    data class Inventory(val entries:List<Entry>,val excluded:Int)

    private fun allowed(run:AgentRuns.Run,project:String,root:Path):Boolean {
        if(run.projectId.isNotBlank() && run.projectId!=project)return false
        return runCatching {
            val dir=localPath(run.folder)
            dir.isAbsolute && dir.canonicalFile.toPath().startsWith(root)
        }.getOrDefault(false)
    }

    fun inventory(project:String,scope:String,members:JSONArray):Inventory {
        val root=Path.of(scope)
        val list=TaskList(runs.all(),workflow.json())
        val tasks=list.rows().associateByTo(mutableMapOf()) { "task/"+it.root.number }
        for(i in 0 until list.plans.length()){
            val plan=list.plans.getJSONObject(i)
            val id=plan.getString("id")
            val nodes=plan.getJSONArray("nodes")
            for(j in 0 until nodes.length()){
                val node=nodes.getJSONObject(j).getString("id")
                list.forNode(id,node)?.let { tasks["node/$id/$node"]=it }
            }
        }
        val result=mutableListOf<Entry>()
        val seen=mutableSetOf<Int>()
        var excluded=0
        for(i in 0 until members.length()){
            val member=members.getJSONObject(i)
            val target=member.getString("target")
            if(target.startsWith("chief/"))continue
            val source=member.optString("sourceProject")
            val task=tasks[target]
            if((source.isNotBlank() && source!=project) || task==null || !allowed(task.root,project,root)){excluded++;continue}
            val visits=(task.attempts+listOfNotNull(task.confirmation)).distinctBy { it.number }
            val authorized=visits.filter { allowed(it,project,root) }
            excluded+=visits.size-authorized.size
            val numbers=authorized.map { it.number }.filter(seen::add)
            if(numbers.isNotEmpty())result+=Entry(task.title,numbers)
        }
        return Inventory(result,excluded)
    }

    internal fun attach(inventory:Inventory,project:String,scope:String,context:TicketContext):JSONObject {
        val root=Path.of(scope)
        val redactor=TurnReplay.Redactor("")
        fun current(number:Int):AgentRuns.Run = requireNotNull(runs.find(number)).also {
            check(allowed(it,project,root)) { "历史尝试已离开当前工作区" }
        }
        val groups=JSONArray()
        for((g,entry) in inventory.entries.withIndex()){
            val attempts=JSONArray()
            for((i,number) in entry.attempts.withIndex()){
                val run=current(number)
                val ref="order/attempt/$g/$i"
                context.register(ref) {
                    current(number)
                    redactor.safe(JSONObject(AgentActivity.detail(runs,workflow,ActivityTarget.Attempt(number)))).toString()
                }
                context.register("$ref/log") {
                    current(number)
                    redactor.safe(runs.events.transcript(number)).toString()
                }
                attempts.put(JSONObject().put("status",run.outcome).put("record",ref).put("log","$ref/log"))
            }
            groups.put(JSONObject().put("title",entry.title).put("attempts",attempts))
        }
        context.register("order/attempts") { groups.toString() }
        return JSONObject().put("ref","order/attempts").put("groups",groups.length()).put("unavailable",inventory.excluded)
    }
}
