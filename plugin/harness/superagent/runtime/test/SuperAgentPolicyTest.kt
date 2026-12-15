package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.AssessmentReason
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.Outcome
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AdmissionDirection
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.Assessment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.EvalConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.ExecutorConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.Rule
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RuleAssessment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SettingsPolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.allowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.anyoneAllowed
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.array
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.assessmentOutcome
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.directionAllowed
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.listedBot
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.obj
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyEffects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyVersion
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Inputs and expected observations were recorded by the unmodified pinned upstream policy.ts. */
class SuperAgentPolicyTest {
    private val corpus:Map<String,Any?> by lazy {
        val text=requireNotNull(javaClass.getResourceAsStream("/superagent/policy-conformance.json")).bufferedReader().use{it.readText()}
        obj(PolicyJson.parse(text),"policy oracle").also{
            assertEquals("8c32a9dc5d72c033816c6a8110b37f40cf94fba4",it["commit"])
            assertEquals("actual-pinned-upstream-policy",it["scope"])
        }
    }
    private fun rows(name:String)=array(corpus[name],name).map{obj(it,name)}
    private fun json(value:Any?)=JSONObject(PolicyJson.stringify(value))
    private fun scope(value:Any?):SourceScope {
        val fields=obj(value,"scope")
        return SourceScope{_,_->ScopeResult(fields["listened"]==true,fields["observed"]==true,fields["row"] as? String,fields["reason"] as? String)}
    }
    private fun compare(label:String,expected:Any?,actual:Any?) {
        fun equal(a:Any?,b:Any?):Boolean=when {
            a is Map<*,*>&&b is Map<*,*>->a.keys==b.keys&&a.keys.all{equal(a[it],b[it])}
            a is List<*>&&b is List<*>->a.size==b.size&&a.indices.all{equal(a[it],b[it])}
            a is Number&&b is Number->a.toDouble()==b.toDouble()
            else->a==b
        }
        assertTrue("$label\nexpected="+PolicyJson.stringify(expected)+"\nactual="+PolicyJson.stringify(actual),equal(expected,actual))
    }
    private fun gate(row:Map<String,Any?>) {
        val settings=SuperAgentSettings.fromValue(row["settings"])
        val trigger=Trigger.fromJson(json(row["trigger"]))
        val thread=AgentThread.fromJson(json(row["thread"]))
        val result=SettingsPolicy(settings,scope(row["scope"])).gate(trigger,thread,emptyList())
        val actual=if(result.admissible)mapOf("admissible" to true,"strength" to result.strength,"basis" to result.basis)
            else mapOf("admissible" to false,"reason" to result.reason)
        compare(row.getValue("id") as String,row["expected"],actual)
    }
    @Test fun humanGateMatrixMatchesActualUpstreamAcrossModesAndSubscriptions() {
        val rows=rows("gates").filter{(it["id"] as String).startsWith("gate-")};assertEquals(486,rows.size);rows.forEach(::gate)
    }
    @Test fun automatedGateMatrixMatchesActualUpstreamAndNeverBecomesExplicit() {
        val rows=rows("gates").filter{(it["id"] as String).startsWith("machine-")};assertEquals(72,rows.size);rows.forEach(::gate)
    }
    private fun revalidate(row:Map<String,Any?>) {
        val actual=SettingsPolicy(SuperAgentSettings.fromValue(row["settings"]),scope(row["scope"]))
            .revalidate(Mandate.fromJson(json(row["mandate"])))
        assertEquals(row["id"] as String,row["expected"],actual)
    }
    @Test fun admissionMandateMatrixMatchesActualUpstream() {
        val rows=rows("mandates").filter{(it["id"] as String).startsWith("mandate-")};assertEquals(288,rows.size);rows.forEach(::revalidate)
    }
    @Test fun followupListedAddressedAndBotMandatesMatchActualUpstream() {
        val rows=rows("mandates").filter{(it["id"] as String).startsWith("legacy-")};assertEquals(144,rows.size);rows.forEach(::revalidate)
    }
    @Test fun settingsDefaultsNormalizationAndVersionMatchActualUpstream() {
        val rows=rows("schemas").filter{it["valid"]==true};assertEquals(5,rows.size)
        for(row in rows){
            val actual=SuperAgentSettings.fromValue(row["input"])
            compare(row["id"] as String,row["expected"],actual.toValue())
            assertEquals(row["id"] as String,row["version"],policyVersion(actual))
            val reloaded=SuperAgentSettings.parse(actual.encode())
            assertEquals(row["version"],policyVersion(reloaded))
        }
    }
    @Test fun invalidSettingsAreRejectedBeforeAnyPolicyIsBuilt() {
        val rows=rows("schemas").filter{it["valid"]==false};assertEquals(25,rows.size)
        val ignored=setOf("schema-5","schema-25","schema-27","schema-28")
        for(row in rows.filter{it["id"] !in ignored})rejects(row["id"] as String){SuperAgentSettings.fromValue(row["input"])}
        for(row in rows.filter{it["id"] in ignored})SuperAgentSettings.fromValue(row["input"])
    }
    @Test fun controlCharactersInSenderIdsMatchUpstreamMembershipAndPolicyVersion() {
        val at = "2026-12-01T00:00:00.000Z"
        val ref = ThreadRef("chat", "thread")
        val thread = AgentThread("chat:thread", ref, at)
        val request = Trigger("event", "chat", listOf(ref), ActorRef("chat", "alice"),
            true, at, "Copy.", emptyMap(), addressed = "direct")
        val scope = SourceScope { _, _ -> ScopeResult(true, false, "room") }
        // Observed with the pinned policy.ts and its SettingsSchema.
        val versions = mapOf(
            '\u001C' to "ce25d8487f1b3d26587ab7cd48484de9",
            '\u001D' to "41ea45f70bef566f0a6fa5d8ce383d0a",
            '\u001E' to "4b69b5d3377432e33ffcefa24e0ad56b",
            '\u001F' to "8de0d8fedd4248dd13e6eeb56e4b3f4f",
            '\u0085' to "21625cdafe1e4de4c1b755b5c56b7b43",
        )
        val trimmedVersion = "f0e8303c48496876ae5036046196bbf3"
        val trimmed = mapOf('\t' to trimmedVersion, '\u2007' to trimmedVersion, '\uFEFF' to trimmedVersion)
        for ((character, version) in versions + trimmed) {
            val sender = character + "alice" + character
            val raw = PolicyJson.stringify(mapOf(
                "policy" to mapOf(
                    "rules" to listOf(Rule("copy", character + "Copy" + character, true, "Copy.").toValue()),
                    "sources" to mapOf("chat" to mapOf("allowed" to listOf(mapOf("id" to sender)))),
                ),
                "eval" to mapOf("mode" to "off"),
            ))
            val settings = SuperAgentSettings.parse(raw)
            val admitted = character in trimmed
            val label = "U+" + character.code.toString(16).uppercase().padStart(4, '0')
            assertEquals(label, if (admitted) "alice" else sender, settings.policy.sources.getValue("chat").allowed.single().id)
            assertEquals(label, version, policyVersion(settings))
            val result = SettingsPolicy(settings, scope).gate(request, thread, emptyList())
            assertEquals(label, admitted, result.admissible)
            assertEquals(label, if (admitted) "explicit" else "not_a_member", result.strength ?: result.reason)
        }
    }
    private fun assessment(value:Any?):Assessment {
        val j=obj(value,"assessment")
        return Assessment(j["decision"] as String,array(j["rule_assessments"],"rule_assessments").map{RuleAssessment.fromValue(it)},
            j["direction"],j["title"] as String,j["scope"] as String,j["reason"] as String,j["intent_evidence"] as? String,
            j["acknowledgement"] as? String,j["worktree_name"] as? String)
    }
    private fun outcome(value:Outcome):Map<String,Any?> {
        val kind=when(value){is Outcome.Accept->"accept";is Outcome.Ignore->"ignore";is Outcome.Unavailable->"unavailable";is Outcome.Stop->"stop"}
        val reason=when(val reason=value.reason){is AssessmentReason.Words->reason.text;is AssessmentReason.Structured->PolicyJson.fromJson(reason.reason.toJson())}
        return linkedMapOf<String,Any?>("kind" to kind,"reason" to reason).also{m->
            if(value.audit!=null)m["audit"]=value.audit
            if(value is Outcome.Accept){m["title"]=value.title;m["scope"]=value.scope
                if(value.acknowledgement!=null)m["acknowledgement"]=value.acknowledgement
                if(value.rules!=null)m["rules"]=value.rules
                if(value.name!=null)m["name"]=value.name}
        }
    }
    @Test fun assessmentConversionMatchesActualUpstreamIncludingObservedProposals() {
        val rows=rows("assessments");assertEquals(66,rows.size)
        for(row in rows){
            val settings=SuperAgentSettings.fromValue(row["settings"]);val strength=row["strength"] as String
            val raw=JSONObject(PolicyJson.stringify(row["assessment"]))
            if(raw.getJSONObject("direction").has("extra")){
                val parsed=AdmissionDirection.fromValue(raw.getJSONObject("direction"))
                raw.getJSONObject("direction").remove("extra")
                val cleaned=AdmissionDirection.fromValue(raw.getJSONObject("direction"))
                val base=assessment(row["assessment"])
                compare(row["id"] as String,
                    outcome(assessmentOutcome(base.copy(direction=cleaned),settings,strength)),
                    outcome(assessmentOutcome(base.copy(direction=parsed),settings,strength)))
                continue
            }
            val result=runCatching{assessmentOutcome(assessment(row["assessment"]),settings,strength)}
            if(row.containsKey("error"))assertEquals(row["id"] as String,row["error"],result.exceptionOrNull()?.message)
            else compare(row["id"] as String,row["expected"],outcome(result.getOrThrow()))
        }
    }
    private fun ticket(id:String,mandate:Mandate)=Ticket(id,"Work","decision",mandate,mutableListOf(),mutableListOf(),mutableListOf(),mutableListOf(),"now","now",Origin("t",listOf("t")))
    @Test fun policyChangeEffectsMatchActualUpstreamRequesterRuleAndModeDistinctions() {
        val rows=rows("effects");assertEquals(10,rows.size)
        for(row in rows){
            val old=SuperAgentSettings.fromValue(row["old"]);val now=SuperAgentSettings.fromValue(row["now"])
            val actual=policyEffects(listOf(ticket("ticket",Mandate.fromJson(json(row["mandate"])))),old,now){settings->
                scope(row[if(settings===old)"oldScope"else"newScope"])}
            compare(row["id"] as String,row["expected"],actual)
        }
    }
    @Test fun operationalSettingsDoNotChangeTheAuthorizationVersion() {
        val base=SuperAgentSettings.parse("{}")
        val operational=base.copy(paused=true,sources=mapOf("chat" to SourceInstance(false,mapOf("pollInterval" to 99))),
            eval=base.eval.copy(timeoutSeconds=600,model=RoleModel("p","m")),executor=ExecutorConfig(maxWorkers=16,prepare="echo prepare"))
        assertEquals(policyVersion(base),policyVersion(operational))
        assertNotEquals(policyVersion(base),policyVersion(base.copy(eval=base.eval.copy(mode="auto"))))
        val policy=SettingsPolicy(operational,SourceScope{_,_->ScopeResult(true)})
        assertTrue(policy.paused);assertEquals(600000,policy.evalTimeoutMs)
    }
    @Test fun sourceIdentityIsScopedAndCaseMatchingDoesNotDependOnTheProcessLocale() {
        val settings=SuperAgentSettings(policy=PolicyConfig(sources=mapOf("chat" to SourcePolicy(listOf(AllowedSender("ALICE"))))))
        assertNotNull(allowedSender(settings,ActorRef("chat","alice")))
        assertNull(allowedSender(settings,ActorRef("other","ALICE")))
        assertTrue(anyoneAllowed(settings));assertFalse(anyoneAllowed(SuperAgentSettings()))
    }
    @Test fun oneInvalidBotEntryInvalidatesTheWholeBotListAsUpstreamDoes() {
        val policy=SourcePolicy(extra=mapOf("bots" to listOf(mapOf("id" to "robot"),mapOf("id" to 12))))
        val settings=SuperAgentSettings(policy=PolicyConfig(sources=mapOf("chat" to policy)))
        assertNull(listedBot(settings,ActorRef("chat","robot")))
    }
    @Test fun directionAndRuleParsersTrimAndIgnoreUnexpectedFieldsAndRejectTypes() {
        val direction=JSONObject().put("implementation_requested",true).put("target_basis","specified")
            .put("requires_design_decision",false).put("evidence","  Request  ")
        assertEquals("Request",AdmissionDirection.fromJson(direction).evidence)
        assertTrue(directionAllowed(direction));direction.put("extra",true);assertTrue(directionAllowed(direction))
        assertFalse(directionAllowed(AdmissionDirection(true,"invalid",false,"evidence")))
        val judgement=RuleAssessment.fromJson(JSONObject().put("rule_id","copy").put("reason","  Asked  ").put("matched",true))
        assertEquals("Asked",judgement.reason)
        assertEquals(judgement,RuleAssessment.fromJson(JSONObject().put("rule_id","copy").put("reason","Asked").put("matched",true).put("extra",1)))
        rejects("string boolean"){RuleAssessment.fromJson(JSONObject().put("rule_id","copy").put("reason","Asked").put("matched","true"))}
    }
    @Test fun explicitFollowupRetainsItsSpecialUpstreamRuleButRecordedScopeCanRevokeIt() {
        val settings=SuperAgentSettings(eval=EvalConfig(mode="off"))
        val mandate=Mandate("explicit","old",mapOf("via" to "followup","source" to "chat","scope" to emptyMap<String,Any?>()),ActorRef("chat","removed"),"Work")
        assertTrue(SettingsPolicy(settings,SourceScope{_,_->ScopeResult(true)}).revalidate(mandate))
        assertFalse(SettingsPolicy(settings,SourceScope{_,_->ScopeResult(false,reason="off")}).revalidate(mandate))
    }
    @Test fun inferredAcceptanceRequiresEveryMatchedRuleToRemainEnabled() {
        val settings=SuperAgentSettings(eval=EvalConfig(mode="auto"),policy=PolicyConfig(rules=listOf(Rule("one","One",true,"Fix"),Rule("two","Two",false,"Other"))))
        val policy=SettingsPolicy(settings,SourceScope{_,_->ScopeResult(true)})
        assertFalse(policy.admitsInferred(emptyList()));assertTrue(policy.admitsInferred(listOf("one")))
        assertFalse(policy.admitsInferred(listOf("one","two")));assertFalse(policy.admitsInferred(listOf("missing")))
        assertFalse(SettingsPolicy(settings.copy(eval=EvalConfig(mode="observe")),SourceScope{_,_->ScopeResult(true)}).admitsInferred(listOf("one")))
    }
    @Test fun orderedJsonMatchesJavascriptIntegerKeysAndNumericForms() {
        val raw="{\"z\":-0,\"10\":1e23,\"2\":0.000001,\"a\":[1e-7,1e21,5e-324],\"s\":\"\\ud800/🔬\"}"
        assertEquals("{\"2\":0.000001,\"10\":1e+23,\"z\":0,\"a\":[1e-7,1e+21,5e-324],\"s\":\"\\ud800/🔬\"}",PolicyJson.stringify(PolicyJson.parse(raw)))
        for(invalid in listOf("{a:1}","[1,]","{\"a\":1,}","{\"a\":01}","true false","\"\\x\""))rejects(invalid){PolicyJson.parse(invalid)}
    }
    private fun rejects(label:String,action:()->Unit) {
        try{action();fail("Expected rejection: $label")}catch(_:IllegalArgumentException){}
    }
}
