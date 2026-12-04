/* Kotlin port of pinned SuperAgent src/policy.ts schemas, admission.ts and limits.ts.
 * MIT, Copyright (c) 2026 DeepSeek Harness Team; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.policy

import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import org.json.JSONObject

data class Rule(val id:String,val name:String,val enabled:Boolean,val instruction:String) {
    fun toValue():NativeData=linkedMapOf("id" to id,"name" to name,"enabled" to enabled,"instruction" to instruction)
    companion object {
        internal fun parse(value:Any?):Rule {val j=obj(value,"rule");j.strict("id","name","enabled","instruction")
            return Rule(ruleId(j["id"]),string(j["name"],"rule.name",true,1,100),boolean(j["enabled"],"rule.enabled"),string(j["instruction"],"rule.instruction",true,1,2000))}
    }
}
data class RoleModel(val provider:String,val model:String,val reasoningEffort:String?=null) {
    fun toValue():NativeData=linkedMapOf<String,Any?>("provider" to provider,"model" to model).also{if(reasoningEffort!=null)it["reasoningEffort"]=reasoningEffort}
    companion object {
        internal fun parse(value:Any?):RoleModel {val j=obj(value,"model");j.strict("provider","model","reasoningEffort")
            return RoleModel(string(j["provider"],"model.provider",true,1),string(j["model"],"model.model",true,1),
                if(j.containsKey("reasoningEffort"))string(j["reasoningEffort"],"model.reasoningEffort",true,1)else null)}
    }
}
data class AllowedSender(val id:String,val name:String?=null) {
    fun toValue():NativeData=linkedMapOf<String,Any?>("id" to id).also{if(name!=null)it["name"]=name}
    companion object {
        internal fun parse(value:Any?):AllowedSender {val j=obj(value,"allowed sender");j.strict("id","name")
            return AllowedSender(string(j["id"],"sender.id",true,1,200),if(j.containsKey("name"))string(j["name"],"sender.name",true,0,100)else null)}
    }
}
data class AdmissionRow(val listedUnaddressed:String?=null,val unlistedAddressed:String?=null,val unlistedUnaddressed:String?=null) {
    operator fun get(cell:String):String?=when(cell){"listedUnaddressed"->listedUnaddressed;"unlistedAddressed"->unlistedAddressed;"unlistedUnaddressed"->unlistedUnaddressed;else->null}
    fun toValue():NativeData=linkedMapOf<String,Any?>().also{m->
        listedUnaddressed?.let{m["listedUnaddressed"]=it};unlistedAddressed?.let{m["unlistedAddressed"]=it};unlistedUnaddressed?.let{m["unlistedUnaddressed"]=it}}
    companion object {
        internal fun parse(value:Any?):AdmissionRow {val j=obj(value,"admission row");j.strict("listedUnaddressed","unlistedAddressed","unlistedUnaddressed")
            fun cell(name:String,explicit:Boolean=false):String? {if(!j.containsKey(name))return null
                val text=string(j[name],name);require(text in if(explicit)listOf("explicit","inferred","ignore")else listOf("inferred","ignore")){"Invalid admission $name"};return text}
            return AdmissionRow(cell("listedUnaddressed"),cell("unlistedAddressed",true),cell("unlistedUnaddressed"))}
    }
}
/** Source-owned policy attributes (including bots) are retained without imposing another Source's schema. */
data class SourcePolicy(val allowed:List<AllowedSender> = emptyList(),val admission:Map<String,AdmissionRow> = emptyMap(),val extra:NativeData=emptyMap()) {
    fun toValue():NativeData=linkedMapOf<String,Any?>("allowed" to allowed.map{it.toValue()},"admission" to admission.mapValues{it.value.toValue()}).also{m->
        extra.forEach{(k,v)->require(k!="allowed"&&k!="admission");m[k]=v}}
    companion object {
        internal fun parse(value:Any?):SourcePolicy {val j=obj(value,"source policy")
            val allowed=array(j.default("allowed",emptyList<Any?>()),"allowed").map(AllowedSender::parse)
            val admission=obj(j.default("admission",emptyMap<String,Any?>()),"admission").mapValues{AdmissionRow.parse(it.value)}
            return SourcePolicy(allowed,admission,j.filterKeys{it!="allowed"&&it!="admission"})}
    }
}
data class PolicyConfig(val rules:List<Rule> = defaultRules(),val sources:Map<String,SourcePolicy> = emptyMap()) {
    fun toValue():NativeData=linkedMapOf("rules" to rules.map{it.toValue()},"sources" to sources.mapValues{it.value.toValue()})
    companion object {
        internal fun parse(value:Any?):PolicyConfig {val j=obj(value,"policy");j.strict("rules","sources")
            val rules=if(j.containsKey("rules"))array(j["rules"],"rules").map(Rule::parse)else defaultRules()
            require(rules.map{it.id}.toSet().size==rules.size){"Duplicate rule IDs"}
            val sources=sourceMap(j.default("sources",emptyMap<String,Any?>()),"policy.sources").mapValues{SourcePolicy.parse(it.value)}
            return PolicyConfig(rules,sources)}
    }
}
data class EvalConfig(val mode:String="observe",val timeoutSeconds:Int=120,val model:RoleModel?=null) {
    fun toValue():NativeData=linkedMapOf("mode" to mode,"timeoutSeconds" to timeoutSeconds,"model" to model?.toValue())
    companion object {
        internal fun parse(value:Any?):EvalConfig {val j=obj(value,"eval");j.strict("mode","timeoutSeconds","model")
            val mode=string(j.default("mode","observe"),"eval.mode");require(mode in listOf("off","observe","auto")){"Invalid eval mode"}
            return EvalConfig(mode,integer(j.default("timeoutSeconds",120),"eval.timeoutSeconds",30,600),j["model"]?.let(RoleModel::parse))}
    }
}
data class ExecutorConfig(val model:RoleModel?=null,val maxWorkers:Int=3,val directory:String="",val prepare:String="",val blockedCommands:List<String> = emptyList()) {
    fun toValue():NativeData=linkedMapOf("model" to model?.toValue(),"maxWorkers" to maxWorkers,"directory" to directory,"prepare" to prepare,"blockedCommands" to blockedCommands)
    companion object {
        internal fun parse(value:Any?):ExecutorConfig {val j=obj(value,"executor");j.strict("model","maxWorkers","directory","prepare","blockedCommands")
            val directory=string(j.default("directory",""),"executor.directory",true)
            require(directory.isEmpty()||directory.startsWith('/')){"An absolute path, or empty for <stateDir>/work"}
            val blocked=array(j.default("blockedCommands",emptyList<Any?>()),"blockedCommands").map{item->
                val name=string(item,"blockedCommand");require(Regex("[A-Za-z0-9._-]+").matches(name)&&name!="."&&name!=".."){"Not a command name"}
                require(name !in listOf("gh","git","lark-cli")){"gh, git, lark-cli cannot be blocked"};name}
            return ExecutorConfig(j["model"]?.let(RoleModel::parse),integer(j.default("maxWorkers",3),"executor.maxWorkers",1,16),
                directory,string(j.default("prepare",""),"executor.prepare",max=4000),blocked)}
    }
}
data class SourceInstance(val enabled:Boolean=true,val config:NativeData=emptyMap()) {
    fun toValue():NativeData=linkedMapOf("enabled" to enabled,"config" to config)
    companion object {
        internal fun parse(value:Any?):SourceInstance {val j=obj(value,"source instance");j.strict("enabled","config")
            return SourceInstance(boolean(j.default("enabled",true),"source.enabled"),obj(j.default("config",emptyMap<String,Any?>()),"source.config"))}
    }
}
/** Validated wire-format entry points preserve upstream defaults and ordered policy hashing. */
data class SuperAgentSettings(
    val paused:Boolean=false,val sources:Map<String,SourceInstance> = emptyMap(),val policy:PolicyConfig=PolicyConfig(),
    val eval:EvalConfig=EvalConfig(),val executor:ExecutorConfig=ExecutorConfig()
) {
    fun toValue():NativeData=linkedMapOf("paused" to paused,"sources" to sources.mapValues{it.value.toValue()},"policy" to policy.toValue(),"eval" to eval.toValue(),"executor" to executor.toValue())
    fun encode():String=PolicyJson.stringify(toValue())
    fun toJson():JSONObject=JSONObject(encode())
    companion object {
        fun parse(raw:String):SuperAgentSettings=fromValue(PolicyJson.parse(raw))
        /** Use parse(raw) when the persisted source-object insertion order must be retained. */
        fun fromJson(value:JSONObject):SuperAgentSettings=fromValue(PolicyJson.fromJson(value))
        fun fromValue(value:Any?):SuperAgentSettings {
            val j=obj(value,"settings");j.strict("paused","sources","policy","eval","executor")
            return SuperAgentSettings(boolean(j.default("paused",false),"paused"),
                sourceMap(j.default("sources",emptyMap<String,Any?>()),"sources").mapValues{SourceInstance.parse(it.value)},
                PolicyConfig.parse(j.default("policy",emptyMap<String,Any?>())),EvalConfig.parse(j.default("eval",emptyMap<String,Any?>())),
                ExecutorConfig.parse(j.default("executor",emptyMap<String,Any?>())))
        }
    }
}
internal fun ruleId(value:Any?):String=string(value,"rule_id").also{require(Regex("[a-zA-Z0-9_-]{1,80}").matches(it)){"Invalid rule ID"}}
private fun sourceMap(value:Any?,name:String):NativeData=obj(value,name).also{j->
    require(j.keys.all{Regex("[a-z][a-z0-9-]*").matches(it)}){"Invalid Source identifier"}}

/** Exact upstream built-in admission rules; these are defaults, not a user prompt update. */
fun defaultRules():List<Rule> = listOf(
    Rule("copy","Copy fixes",true,"Explicit requests to correct a typo, wording, punctuation or existing translation. Preserve product promises and business meaning."),
    Rule("visual","Visual fixes",true,"Explicit implementation requests for local spacing, alignment, overflow or styling, with a specified target or an objectively established existing standard/correct state to restore. Locating an element or calling it inconsistent, unattractive or hard to understand does not establish a target. Do not invent visual style, information hierarchy, rendering or interaction decisions. No redesign, new interaction or behavior. A known spacing defect does not authorize adjacent undefined restyling; assess only a clearly separable authorized scope. If direction or scope is unsettled, observe only: no acknowledgement, worker or unsolicited question.")
)

data class RuleAssessment(val ruleId:String,val reason:String,val matched:Boolean) {
    fun toValue():NativeData=linkedMapOf("rule_id" to ruleId,"reason" to reason,"matched" to matched)
    companion object {
        fun fromJson(j:JSONObject):RuleAssessment=fromValue(PolicyJson.fromJson(j))
        fun fromValue(value:Any?):RuleAssessment {val j=obj(value,"rule assessment");j.strict("rule_id","reason","matched")
            return RuleAssessment(ruleId(j["rule_id"]),string(j["reason"],"reason",true,1,500),boolean(j["matched"],"matched"))}
    }
}
data class AdmissionDirection(val implementationRequested:Boolean,val targetBasis:String,val requiresDesignDecision:Boolean,val evidence:String) {
    fun toValue():NativeData=linkedMapOf("implementation_requested" to implementationRequested,"target_basis" to targetBasis,"requires_design_decision" to requiresDesignDecision,"evidence" to evidence)
    companion object {
        fun fromJson(j:JSONObject):AdmissionDirection=fromValue(PolicyJson.fromJson(j))
        fun fromValue(value:Any?):AdmissionDirection {val j=obj(value,"direction");j.strict("implementation_requested","target_basis","requires_design_decision","evidence")
            val target=string(j["target_basis"],"target_basis");require(target in listOf("specified","existing-standard","undetermined")){"Invalid target_basis"}
            return AdmissionDirection(boolean(j["implementation_requested"],"implementation_requested"),target,
                boolean(j["requires_design_decision"],"requires_design_decision"),string(j["evidence"],"evidence",true,1,700))}
    }
}
data class Assessment(val decision:String,val ruleAssessments:List<RuleAssessment>,val direction:Any?,val title:String,val scope:String,
    val reason:String,val intentEvidence:String?=null,val acknowledgement:String?=null,val worktreeName:String?=null)
