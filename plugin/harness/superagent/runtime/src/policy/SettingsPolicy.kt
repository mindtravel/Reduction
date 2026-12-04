/* Kotlin port of pinned SuperAgent src/policy.ts, commit 8c32a9dc5d72c033816c6a8110b37f40cf94fba4.
 * MIT, Copyright (c) 2026 DeepSeek Harness Team; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.policy

import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.GateResult
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.Policy
import com.mindtravel.reduction.plugin.harness.superagent.core.Reason
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.record
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import java.util.Locale

const val POLICY_REVISION="mandate-v3"
val ADMISSION_DEFAULTS:Map<String,String> = mapOf("listedUnaddressed" to "inferred","unlistedAddressed" to "ignore","unlistedUnaddressed" to "ignore")

/** Only authorization inputs affect this version; model, scheduling and Source polling settings do not. */
fun policyVersion(settings:SuperAgentSettings):String=key(POLICY_REVISION,PolicyJson.stringify(linkedMapOf(
    "rules" to settings.policy.rules.map{it.toValue()},"mode" to settings.eval.mode,"sources" to settings.policy.sources.mapValues{it.value.toValue()})))
private fun sameName(a:String,b:String)=a.lowercase(Locale.ROOT)==b.lowercase(Locale.ROOT)
fun allowedSender(settings:SuperAgentSettings,actor:ActorRef):AllowedSender? = settings.policy.sources[actor.source]?.allowed?.find{sameName(it.id,actor.id)}
fun listedBot(settings:SuperAgentSettings,actor:ActorRef):AllowedSender? {
    val raw=settings.policy.sources[actor.source]?.extra?.get("bots") ?: emptyList<Any?>()
    // The upstream catches the whole bot-list parse, rather than retaining its valid subset.
    val bots=try{array(PolicyJson.fromJson(raw),"bots").map(AllowedSender::parse)}catch(_:IllegalArgumentException){emptyList()}
    return bots.find{sameName(it.id,actor.id)}
}
fun anyoneAllowed(settings:SuperAgentSettings)=settings.policy.sources.values.any{it.allowed.isNotEmpty()}
private fun senderName(sender:AllowedSender)=sender.name?.takeIf{it.isNotEmpty()} ?: sender.id
private fun participating(thread:AgentThread,tickets:List<Ticket>):Boolean=(thread.subscriptions+tickets.map{it.id}).any{thread.context?.contains(it)!=true}
private fun admissionCell(allowed:Boolean,addressed:Boolean):String?=if(allowed){if(addressed)null else "listedUnaddressed"}else if(addressed)"unlistedAddressed" else "unlistedUnaddressed"
private fun admissionOf(settings:SuperAgentSettings,source:String,row:String?,cell:String):String =
    row?.let{settings.policy.sources[source]?.admission?.get(it)?.get(cell)} ?: ADMISSION_DEFAULTS.getValue(cell)
private fun rank(strength:String)=when(strength){"ignore"->0;"inferred"->1;"explicit"->2;else->error("Unknown admission strength")}
private fun rules(basis:NativeData):List<String> = (basis["rules"] as? List<*>)?.map{it as String} ?: emptyList()
private fun observed(basis:NativeData)=basis["observation"]!=null

/** Stateless concrete core Policy. Source listening remains a separate Source-owned port. */
class SettingsPolicy(private val settings:SuperAgentSettings,private val sources:SourceScope):Policy {
    override val version=policyVersion(settings)
    override val paused=settings.paused
    override val evalTimeoutMs=settings.eval.timeoutSeconds*1000L
    private val mode=settings.eval.mode
    private fun record(trigger:Trigger,row:String?,allowed:AllowedSender?=null):LinkedHashMap<String,Any?> =
        linkedMapOf<String,Any?>("source" to trigger.source,"scope" to trigger.meta).also{m->
            if(row!=null)m["row"]=row;if(allowed!=null)m["sender"]=senderName(allowed)}
    private fun reject(reason:String)=GateResult(false,reason=reason)
    private fun accept(strength:String,basis:NativeData)=GateResult(true,strength,basis)

    private fun machineGate(trigger:Trigger):GateResult {
        val bot=trigger.actor.id.takeIf{it.isNotEmpty()}?.let{listedBot(settings,trigger.actor)}
        if(trigger.actor.id.isNotEmpty()&&bot==null)return reject("not_human")
        val scope=sources.scope(trigger.source,trigger.meta)
        if(!scope.listened||(trigger.addressed.isNullOrEmpty()&&!scope.observed))return reject("not_human")
        val basis=record(trigger,scope.row)
        if(bot!=null){
            if(mode=="off")return reject("admission_ignored")
            basis["via"]="bot";basis["sender"]=senderName(bot)
            if(!trigger.addressed.isNullOrEmpty())basis["addressed"]=trigger.addressed
            basis["observation"]=mapOf("mode" to mode)
            return accept("inferred",basis)
        }
        val cell="unlistedUnaddressed"
        if(admissionOf(settings,trigger.source,scope.row,cell)!="inferred"||mode=="off")return reject("admission_ignored")
        basis["via"]="admission";basis["cell"]=cell;basis["observation"]=mapOf("mode" to mode)
        return accept("inferred",basis)
    }
    override fun gate(trigger:Trigger,thread:AgentThread,tickets:List<Ticket>):GateResult {
        if(!trigger.human)return machineGate(trigger)
        val allowed=allowedSender(settings,trigger.actor)
        val scope=sources.scope(trigger.source,trigger.meta)
        val row=scope.row.takeIf{scope.listened}
        val recorded=record(trigger,row,allowed)
        val addressed=!trigger.addressed.isNullOrEmpty()
        if(allowed!=null&&addressed)return accept("explicit",recorded.apply{put("via","addressed");put("addressed",trigger.addressed)})
        val cell=requireNotNull(admissionCell(allowed!=null,addressed))
        val receivable=addressed||(scope.listened&&scope.observed)
        val admission=if(receivable)admissionOf(settings,trigger.source,row,cell)else "ignore"
        val basis=LinkedHashMap(recorded).apply{put("via","admission");put("cell",cell);if(addressed)put("addressed",trigger.addressed)}
        if(admission=="explicit")return accept("explicit",basis)
        if(!(trigger.addressed=="direct"&&allowed==null)&&(allowed!=null||mode!="off")&&participating(thread,tickets))
            return accept(if(allowed!=null)"explicit" else "inferred",recorded.apply{put("via","followup")})
        if(admission=="inferred"&&mode!="off")return accept("inferred",basis.apply{put("observation",mapOf("mode" to mode))})
        return reject(if(allowed==null)"not_a_member" else if(receivable&&admission=="ignore")"admission_ignored" else "no_mention")
    }
    override fun admitsInferred(rules:List<String>) = mode=="auto"&&rules.isNotEmpty()&&rules.all{id->settings.policy.rules.any{it.enabled&&it.id==id}}
    override fun revalidate(mandate:Mandate):Boolean {
        val basis=mandate.basis
        val source=(basis["source"] as? String)?.takeIf{it.isNotEmpty()}
        val scope=basis["scope"]?.let{obj(it,"Mandate scope")}
        val current=if(source!=null&&scope!=null)sources.scope(source,scope)else null
        if(current!=null&&!current.listened)return false
        fun rulesOn()=rules(basis).all{id->settings.policy.rules.any{it.enabled&&it.id==id}}
        val via=basis["via"]
        if(via=="followup")return mandate.strength=="explicit"||(mode=="auto"&&rulesOn())
        if(via=="bot"&&listedBot(settings,mandate.actor)==null)return false
        if(via=="admission"){
            val cell=basis["cell"] as String
            val listed=allowedSender(settings,mandate.actor)!=null
            if(cell=="unlistedAddressed"&&listed)return true
            val now=if(cell=="unlistedUnaddressed"&&listed)"listedUnaddressed" else cell
            if(now=="listedUnaddressed"&&!listed)return false
            val admission=admissionOf(settings,source ?: "",current?.row?.takeIf{current.listened},now)
            if(rank(admission)<rank(mandate.strength))return false
            if(mandate.strength=="explicit")return true
        }else if(via!="bot"&&allowedSender(settings,mandate.actor)==null)return false
        if(via in listOf("admission","listed","bot")&&observed(basis))return mode=="auto"&&rulesOn()
        return true
    }
}
fun settingsPolicy(settings:SuperAgentSettings,sources:SourceScope):Policy=SettingsPolicy(settings,sources)

fun directionAllowed(value:Any?):Boolean = try {
    val direction=AdmissionDirection.fromValue(if(value is AdmissionDirection)value.toValue()else value)
    direction.implementationRequested&&direction.targetBasis!="undetermined"&&!direction.requiresDesignDecision
}catch(_:IllegalArgumentException){false}

/** Assessor audit is context, while Engine independently checks the resulting authorization. */
fun assessmentOutcome(assessment:Assessment,settings:SuperAgentSettings,strength:String):Outcome {
    val enabled=settings.policy.rules.filter{it.enabled}
    val judged=assessment.ruleAssessments
    val ids=judged.map{it.ruleId}.toSet()
    require(judged.size==enabled.size&&ids.size==judged.size&&enabled.all{it.id in ids}){
        "Exactly one assessment for every enabled rule is required; disabled, unknown or missing rule IDs are not allowed"}
    val matches=judged.filter{it.matched}.map{linkedMapOf("rule_id" to it.ruleId,"reason" to it.reason)}
    val direction=if(assessment.direction is AdmissionDirection)assessment.direction.toValue()else PolicyJson.fromJson(assessment.direction)
    val audit=linkedMapOf<String,Any?>("matches" to matches,"rule_assessments" to judged.map{it.toValue()},"direction" to direction)
    if(!assessment.intentEvidence.isNullOrEmpty())audit["intent_evidence"]=assessment.intentEvidence
    val words=AssessmentReason.Words(assessment.reason)
    if(assessment.decision=="ignore")return Outcome.Ignore(words,audit)
    if(assessment.decision=="unavailable")return Outcome.Unavailable(words,audit)
    require(assessment.decision=="accept"){"Invalid assessment decision"}
    if(!directionAllowed(assessment.direction))return Outcome.Ignore(AssessmentReason.Structured(Reason("directionUnsettled")),audit)
    if(matches.isEmpty())return Outcome.Ignore(AssessmentReason.Structured(Reason("noRuleMatched")),audit)
    require(!assessment.intentEvidence.isNullOrEmpty()){"Acceptance requires intent_evidence"}
    if(strength=="inferred"&&settings.eval.mode!="auto"){
        val proposal=linkedMapOf<String,Any?>("title" to assessment.title,"scope" to assessment.scope)
        if(assessment.worktreeName!=null)proposal["worktree_name"]=assessment.worktreeName
        audit["would_accept"]=true;audit["proposal"]=proposal
        return Outcome.Ignore(AssessmentReason.Structured(Reason("observed",mapOf("text" to assessment.reason))),audit)
    }
    return Outcome.Accept(assessment.title,assessment.scope,words,assessment.acknowledgement?.takeIf{it.isNotEmpty()},
        matches.map{it.getValue("rule_id")},audit,assessment.worktreeName?.takeIf{it.isNotEmpty()})
}

/** Effects use current Source scope, and distinguish revoked requester authority from leaving auto mode. */
fun policyEffects(tickets:List<Ticket>,old:SuperAgentSettings,now:SuperAgentSettings,scope:(SuperAgentSettings)->SourceScope):Map<String,NativeData> {
    val before=SettingsPolicy(old,scope(old));val after=SettingsPolicy(now,scope(now))
    val effects=linkedMapOf<String,NativeData>()
    for(ticket in tickets){
        val changes=rules(ticket.mandate.basis).mapNotNull{id->
            val was=old.policy.rules.find{it.id==id};val current=now.policy.rules.find{it.id==id}
            if(current?.enabled!=true){if(was?.enabled==true)linkedMapOf<String,Any?>("id" to id,"name" to was.name,"change" to "disabled")else null}
            else if(was?.toValue()==current.toValue())null
            else linkedMapOf("id" to id,"name" to current.name,"change" to "changed","instruction" to current.instruction)
        }
        val effect=linkedMapOf<String,Any?>();if(changes.isNotEmpty())effect["rules"]=changes
        if(before.revalidate(ticket.mandate)&&!after.revalidate(ticket.mandate)){
            val asBefore=now.copy(eval=old.eval,policy=now.policy.copy(rules=old.policy.rules))
            if(!SettingsPolicy(asBefore,scope(now)).revalidate(ticket.mandate)){
                effect["requesterAllowed"]=false;effect["requester"]=linkedMapOf("source" to ticket.mandate.actor.source,"id" to ticket.mandate.actor.id)
            }else if(ticket.mandate.strength=="inferred"&&old.eval.mode=="auto"&&now.eval.mode!="auto")effect["proactive"]=false
        }
        if(effect.isNotEmpty())effects[ticket.id]=effect
    }
    return effects
}
