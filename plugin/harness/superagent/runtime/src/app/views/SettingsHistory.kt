/* Kotlin port of pinned app/settings-history.ts. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views

import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.obj
import org.json.JSONObject

private fun same(a:Any?,b:Any?)=PolicyJson.stringify(a)==PolicyJson.stringify(b)
private fun truthy(value:Any?)=value!=null&&value!=false&&value!=""&&!(value is Number&&value.toDouble()==0.0)
private fun fieldChanges(id:String,fields:List<NativeData>,a:NativeData,b:NativeData,part:Boolean=false):List<JSONObject> {
    val changes=mutableListOf<JSONObject>()
    fun change(code:String,field:String)=obj("code" to code,"source" to id,"part" to true.takeIf{part},"field" to field)
    for(field in fields) {
        val key=field["key"] as String;val from=a[key];val to=b[key]
        if(same(from,to))continue
        if(field["type"]=="rows") {
            val columns=(field["columns"] as List<*>).map{it as Map<*,*>};val rowKey=columns.first()["key"] as String
            fun rows(value:Any?):Map<String,Map<*,*>> = (value as? List<*>).orEmpty().associate { item->
                val row=item as Map<*,*>; (if(row.containsKey(rowKey))row[rowKey]?.toString()?:"null" else "undefined") to row
            }
            fun label(row:Map<*,*>?,item:String):String {
                val value=columns.getOrNull(1)?.get("key")?.let{row?.get(it)}
                return if(truthy(value))value.toString() else item
            }
            val old=rows(from);val next=rows(to)
            val added=next.keys.filter{it !in old}.map{label(next[it],it)}
            val removed=old.keys.filter{it !in next}.map{label(old[it],it)}
            val changed=next.keys.filter{it in old&&!same(old[it],next[it])}.map{label(next[it],it)}
            for((code,items) in listOf("sourceRowsAdded" to added,"sourceRowsRemoved" to removed,"sourceRowsChanged" to changed))
                if(items.isNotEmpty())changes+=change(code,key).put("items",wire(items))
        } else changes+=merge(change("sourceField",key),obj("from" to from,"to" to to))
    }
    return changes
}
fun settingsChanges(host:ViewHost,before:SuperAgentSettings,after:SuperAgentSettings):List<JSONObject> {
    val changes=mutableListOf<JSONObject>();val sources=host.sources
    for(rule in after.policy.rules) {
        val old=before.policy.rules.find{it.id==rule.id}
        if(old==null){changes+=obj("code" to "ruleAdded","name" to rule.name);continue}
        if(old.name!=rule.name)changes+=obj("code" to "ruleRenamed","from" to old.name,"to" to rule.name)
        if(old.instruction!=rule.instruction)changes+=obj("code" to "ruleInstruction","name" to rule.name)
        if(old.enabled!=rule.enabled)changes+=obj("code" to if(rule.enabled)"ruleEnabled" else "ruleDisabled","name" to rule.name)
    }
    before.policy.rules.filter{old->after.policy.rules.none{it.id==old.id}}.forEach{changes+=obj("code" to "ruleRemoved","name" to it.name)}
    for(id in (before.policy.sources.keys+after.policy.sources.keys).distinct()) {
        val kind=sources.kind(id)
        fun fill(part:SourcePolicy?):NativeData {
            val value=part?.toValue()?.filterKeys{it!="admission"}.orEmpty()
            return kind?.parsePolicy?.invoke(value)?:value
        }
        val presentation=if(kind?.parsePolicy==null)null else checkNotNull(host.sourcePresentation(id)?.policy){"Source policy presentation is unavailable: "+id}
        changes+=fieldChanges(id,presentation?.fields.orEmpty(),fill(before.policy.sources[id]),fill(after.policy.sources[id]),true)
        if(!same(before.policy.sources[id]?.toValue()?.get("admission")?:emptyMap<String,Any>(),after.policy.sources[id]?.toValue()?.get("admission")?:emptyMap<String,Any>()))
            changes+=obj("code" to "sourceAdmission","source" to id,"part" to true)
    }
    fun changed(code:String,a:Any?,b:Any?,values:Boolean=true) { if(!same(a,b))changes+=obj("code" to code,"from" to a.takeIf{values},"to" to b.takeIf{values}) }
    changed("mode",before.eval.mode,after.eval.mode);changed("timeout",before.eval.timeoutSeconds,after.eval.timeoutSeconds)
    changed("evalModel",before.eval.model?.toValue(),after.eval.model?.toValue(),false)
    changed("executorModel",before.executor.model?.toValue(),after.executor.model?.toValue(),false)
    changed("maxWorkers",before.executor.maxWorkers,after.executor.maxWorkers)
    if(before.paused!=after.paused)changes+=obj("code" to if(after.paused)"paused" else "resumed")
    changed("executionDirectory",before.executor.directory,after.executor.directory)
    changed("prepareCommand",before.executor.prepare,after.executor.prepare,false)
    changed("blockedCommands",before.executor.blockedCommands.joinToString(" "),after.executor.blockedCommands.joinToString(" "))
    for(id in (before.sources.keys+after.sources.keys).distinct()) {
        val old=before.sources[id];val next=after.sources[id];val kind=sources.kind(id)
        if((old?.enabled?:true)!=(next?.enabled?:true))changes+=obj("code" to if(next?.enabled==false)"sourceDisabled" else "sourceEnabled","source" to id)
        fun fill(value:SourceInstance?)=kind?.parseConfig?.invoke(value?.config.orEmpty())?:value?.config.orEmpty()
        changes+=fieldChanges(id,kind?.fields.orEmpty(),fill(old),fill(next))
    }
    return changes
}
fun policyHistory(host:ViewHost,policyVersionValue:String):JSONObject {
    val store=host.store;val versions=store.settingsHistory(30)
    return obj("current" to (store.get("settings-revision")?:0),"policyVersion" to policyVersionValue,"items" to versions.mapIndexed{index,version->
        val previous=versions.getOrNull(index+1)
        val changes=if(previous!=null&&previous.revision==version.revision-1)
            runCatching{settingsChanges(host,previous.settings,version.settings)}.getOrNull() else null
        obj("revision" to version.revision,"savedAt" to version.savedAt,"source" to version.source,"block" to version.block,
            "policyVersion" to version.policyVersion,"policyChanged" to version.policyChanged,
            "notified" to version.notified.map{obj("id" to it,"title" to (store.tickets.get(it)?.title?:it))},
            "changes" to (changes?:JSONObject.NULL))
    })
}
