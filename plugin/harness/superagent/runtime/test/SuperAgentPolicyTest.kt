package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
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
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.assessmentOutcome
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.directionAllowed
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.listedBot
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyEffects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyVersion
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Admission, mandate revalidation, assessment conversion and policy effects of the Reduction policy. */
class SuperAgentPolicyTest {
    private val at="2026-12-01T00:00:00.000Z"
    private val main=ThreadRef("chat","main")
    private val listening=SourceScope{_,_->ScopeResult(true,false,"room")}
    private fun settings(mode:String,vararg allowed:String)=SuperAgentSettings(eval=EvalConfig(mode=mode),
        policy=PolicyConfig(rules=listOf(Rule("copy","Copy",true,"Copy.")),sources=mapOf("chat" to SourcePolicy(allowed.map{AllowedSender(it)}))))
    private fun request(actor:String,addressed:String?="direct")=
        Trigger("t-"+actor,"chat",listOf(main),ActorRef("chat",actor),true,at,"Copy.",emptyMap(),addressed=addressed)
    private fun thread()=AgentThread("chat:main",main,at)
    @Test fun onlyListedSendersWhoAddressTheAgentGetAnExplicitMandate() {
        val policy=SettingsPolicy(settings("off","alice"),listening)
        val listed=policy.gate(request("alice"),thread(),emptyList())
        assertTrue(listed.admissible);assertEquals("explicit",listed.strength);assertEquals("addressed",listed.basis!!["via"])
        assertEquals("not_a_member",policy.gate(request("mallory"),thread(),emptyList()).reason)
        assertEquals("no_mention",policy.gate(request("alice",null),thread(),emptyList()).reason)
        assertEquals("not_human",policy.gate(request("robot").copy(human=false),thread(),emptyList()).reason)
    }
    @Test fun removingTheRequesterRevokesTheMandateAndReachesItsTicketAsAnEffect() {
        val before=settings("off","alice");val after=settings("off")
        val basis=SettingsPolicy(before,listening).gate(request("alice"),thread(),emptyList()).basis!!
        val mandate=Mandate("explicit",policyVersion(before),basis,ActorRef("chat","alice"),"Copy.")
        assertTrue(SettingsPolicy(before,listening).revalidate(mandate))
        assertFalse(SettingsPolicy(after,listening).revalidate(mandate))
        assertFalse(SettingsPolicy(before,SourceScope{_,_->ScopeResult(false,reason="off")}).revalidate(mandate))
        val effects=policyEffects(listOf(ticket("kept",mandate)),before,after){listening}
        assertEquals(false,effects.getValue("kept")["requesterAllowed"])
        assertTrue(policyEffects(listOf(ticket("kept",mandate)),before,before){listening}.isEmpty())
    }
    @Test fun assessmentNeedsEveryEnabledRuleAndOnlyAcceptsSettledMatchedWork() {
        val auto=settings("auto","alice")
        fun assessed(matched:Boolean,judged:List<RuleAssessment> =listOf(RuleAssessment("copy","Asked",matched)),
                     direction:AdmissionDirection=AdmissionDirection(true,"specified",false,"Copy it"))=
            Assessment("accept",judged,direction,"Copy","Copy the file","Asked","Copy it please")
        assertEquals(listOf("copy"),(assessmentOutcome(assessed(true),auto,"explicit") as Outcome.Accept).rules)
        assertTrue(assessmentOutcome(assessed(false),auto,"explicit") is Outcome.Ignore)
        assertTrue(assessmentOutcome(assessed(true,direction=AdmissionDirection(true,"specified",true,"Which?")),auto,"explicit") is Outcome.Ignore)
        rejects("missing rule assessment"){assessmentOutcome(assessed(true,emptyList()),auto,"explicit")}
        // Inferred work in observe mode is recorded as an observation, never accepted.
        assertTrue(assessmentOutcome(assessed(true),settings("observe","alice"),"inferred") is Outcome.Ignore)
        assertTrue(assessmentOutcome(assessed(true),auto,"inferred") is Outcome.Accept)
    }
    @Test fun controlCharactersInSenderIdsKeepMembershipAndPolicyVersionStable() {
        val at = "2026-12-01T00:00:00.000Z"
        val ref = ThreadRef("chat", "thread")
        val thread = AgentThread("chat:thread", ref, at)
        val request = Trigger("event", "chat", listOf(ref), ActorRef("chat", "alice"),
            true, at, "Copy.", emptyMap(), addressed = "direct")
        val scope = SourceScope { _, _ -> ScopeResult(true, false, "room") }
        // Saved mandates carry these versions; a different digest would revoke them.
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
    private fun ticket(id:String,mandate:Mandate)=Ticket(id,"Work","decision",mandate,mutableListOf(),mutableListOf(),mutableListOf(),mutableListOf(),"now","now",Origin("t",listOf("t")))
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
    @Test fun oneInvalidBotEntryInvalidatesTheWholeBotList() {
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
    @Test fun explicitFollowupRetainsItsSpecialRuleButRecordedScopeCanRevokeIt() {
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
