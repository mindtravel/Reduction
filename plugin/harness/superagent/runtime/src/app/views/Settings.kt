/* Kotlin port of pinned app/views/settings.ts and execution-environment declarations. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views

import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyVersion
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceRegistry
import java.io.File
import org.json.JSONObject

private val setupFields=mapOf("github" to listOf("repository","cli"),"feishu" to listOf("cli"))
private val executorVariables=listOf(
    obj("key" to "DSH_SUPERAGENT_DIR","ticket" to true,"description" to Localized("这个任务的执行目录；执行器 Session 在其中工作","This ticket's directory; the executor Session works in it")),
    obj("key" to "DSH_SUPERAGENT_NAME","ticket" to true,"description" to Localized("任务的短名，也是执行目录的名字","The ticket's short name, also its directory's name")),
    obj("key" to "DSH_SUPERAGENT_TICKET","ticket" to true,"description" to Localized("任务 id","The ticket id")),
    obj("key" to "DSH_SUPERAGENT_BLOCKED_COMMANDS","description" to Localized("这个执行环境禁止调用的命令，以空格分隔；不要运行它们","Commands blocked in this execution environment, separated by spaces; never run them"))
)
fun declaredVariables(sources:SourceRegistry,settings:SuperAgentSettings):List<JSONObject> {
    val on=sources.environments(settings).map{it.first.kind}.toSet()
    return listOf(obj("owner" to "executor","enabled" to true,"variables" to executorVariables))+
        sources.declarations().map{(kind,variables)->obj("owner" to kind,"enabled" to (kind in on),
            "variables" to variables.map{obj("key" to it.key,"description" to it.description)})}
}
fun settingsView(host:ViewHost,health:Map<String,Health>,setup:SetupState,stateDir:String,taskRoot:String=stateDir):JSONObject {
    val store=host.store;val sources=host.sources;val settings=store.settings()
    fun block(name:String,value:Any)=obj("value" to value,"revision" to store.blockRevision(name))
    val rows=sources.instances(settings).map{instance->
        val kind=sources.kind(instance.kind);val presentation=host.sourcePresentation(instance.id)
        val row=obj("id" to instance.id,"kind" to instance.kind,"title" to (kind?.title?:Localized(instance.id,instance.id)),
            "description" to (kind?.description?:Localized("","")),"installed" to instance.installed,
            "value" to obj("enabled" to instance.enabled,"config" to instance.config),"revision" to store.blockRevision("source:"+instance.id),
            "restarts" to (setupFields[instance.id]?:kind?.setup?.accountFields.orEmpty()),"fields" to kind?.fields.orEmpty(),
            "facts" to (if(kind==null)null else presentation?.facts?.invoke(setup.deployment)).orEmpty(),
            "labels" to (store.get("source-labels:"+instance.id)?:emptyMap<String,String>()),"problem" to problemOf(instance.id,setup))
        if(kind?.parsePolicy!=null) {
            val policy=checkNotNull(presentation?.policy){"Source policy presentation is unavailable: "+instance.id}
            val part=checkNotNull(sources.policyPart(instance.id))
            val shown=obj("fields" to policy.fields,"explicit" to policy.explicit,
                "rows" to policy.rows?.invoke(sources.instance(instance.id)?.config.orEmpty()))
            kind.policySync?.let { sync->shown.put("sync",obj("label" to checkNotNull(policy.syncLabel){"Source sync label is unavailable: "+instance.id},
                "ready" to sync.ready(part),"health" to health["sync:"+instance.id])) }
            row.put("policy",shown)
        }
        row
    }
    return obj("policyVersion" to policyVersion(settings),"blocks" to obj("policy" to block("policy",settings.policy.toValue()),
        "eval" to block("eval",settings.eval.toValue()),"executor" to block("executor",settings.executor.toValue())),"sources" to rows,
        "environment" to obj("root" to settings.executor.directory.ifEmpty{File(taskRoot,"work").path},"variables" to declaredVariables(sources,settings)))
}
