package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AdmissionRow
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.ChannelLink
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceChannel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceEnvironment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceRegistry
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceSearch
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.VariableSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CompletableFuture

class SuperAgentSourceRegistryTest {
    private fun probe(id:String="probe",health:List<String> = emptyList())=SourceKind(id,Localized(id,id),Localized("",""),{ value->
        require(value.keys.all { it=="interval" })
        val interval=value["interval"] ?: 5
        require(interval is Int && interval>=1)
        mapOf("interval" to interval)
    },health)
    @Test fun configuredMissingKindsDoNotListenWhileUnknownKindsKeepTheUpstreamDefault() {
        val settings=SuperAgentSettings(sources=linkedMapOf("probe" to SourceInstance(false,mapOf("interval" to 9)),"retired" to SourceInstance(true,mapOf("x" to 1))))
        val registry=SourceRegistry({settings})
        registry.register(probe());registry.register(probe("alpha"))
        assertEquals(listOf("alpha","probe","retired"),registry.instances().map { it.id })
        assertEquals(listOf(true,false,true),registry.instances().map { it.enabled })
        assertFalse(registry.instances().last().installed)
        assertEquals(ScopeResult(false,reason="source_not_installed"),registry.scope("retired",emptyMap()))
        assertEquals(ScopeResult(true,false),registry.scope("unknown",emptyMap()))
        assertEquals(ScopeResult(false,reason="source_disabled"),registry.scope("probe",emptyMap()))
    }
    @Test fun invalidStoredConfigDisablesTheInstanceAndUsesDefaultsButSubmittedConfigIsRejected() {
        val settings=SuperAgentSettings(sources=mapOf("probe" to SourceInstance(true,mapOf("interval" to 0))))
        val registry=SourceRegistry({settings});registry.register(probe())
        assertEquals(mapOf("interval" to 5),registry.instance("probe")!!.config)
        assertFalse(registry.enabled("probe"))
        assertThrows(IllegalArgumentException::class.java) { registry.validate("probe",SourceInstance(true,mapOf("interval" to 0))) }
        assertEquals(SourceInstance(true,mapOf("interval" to 5)),registry.validate("probe",SourceInstance()))
        assertThrows(IllegalStateException::class.java) { registry.validate("absent",SourceInstance()) }
    }
    @Test fun channelSendRetainsSentGoneAndWaitingAsDifferentResults() {
        val registry=SourceRegistry({SuperAgentSettings()})
        val sent=mutableListOf<String>()
        registry.register(probe().copy(channel=object:SourceChannel {
            override fun allowed(address:Map<String,String>,config:NativeData)=address["room"]=="ours"
            override fun send(message:OutboundMessage)=CompletableFuture.completedFuture(SendResult.sent).also { sent+=message.id }
            override fun link(address:Map<String,String>,links:Map<String,String>)=ChannelLink("https://probe/"+address["room"],Localized("探针","Probe"))
        }))
        fun message(source:String)=OutboundMessage("out",ChannelRef(source,"one",mapOf("room" to "ours")),"hello","reply")
        registry.register(probe("quiet"))
        assertEquals(SendResult.sent,registry.send(message("probe")).toCompletableFuture().get())
        assertEquals(listOf("out"),sent)
        assertEquals(SendResult.gone,registry.send(message("quiet")).toCompletableFuture().get())
        assertEquals(SendResult.waiting,registry.send(message("missing")).toCompletableFuture().get())
        assertTrue(registry.channelAllowed(message("probe").channel))
        assertFalse(registry.channelAllowed(ChannelRef("probe","two",mapOf("room" to "other"))))
        assertFalse(registry.channelAllowed(message("missing").channel))
        assertEquals("https://probe/ours",registry.link(message("probe").channel,emptyMap()).url)
        assertEquals("",registry.link(message("missing").channel,emptyMap()).url)
    }
    @Test fun registeredHealthOwnershipSurvivesFailedRegistrationAndLateReports() {
        val board=HealthBoard();val runtime=board.claim("runtime",Health("ready","owner"))
        val registry=SourceRegistry({SuperAgentSettings()},board)
        val trace=mutableListOf<JSONObject>()
        fun observe(event:String) {
            val present=registry.kind("probe")!=null
            trace+=JSONObject().put("event",event).put("state",if(present)"Registered" else "Absent")
                .put("proof",JSONObject().put("installed",present).put("sourceHealth",board.all["probe"]?.state ?: JSONObject.NULL)
                    .put("runtimeHealth",board.all["runtime"]?.detail ?: JSONObject.NULL))
        }
        assertThrows(IllegalStateException::class.java) { registry.register(probe(health=listOf("probe","runtime"))) }
        assertNull(board.all["probe"]);assertEquals("owner",runtime.get()!!.detail);observe("SR02")
        val close=registry.register(probe(health=listOf("probe")));observe("SR01")
        val old=registry.healthEntries(listOf("probe")).getValue("probe")
        assertThrows(IllegalStateException::class.java) { registry.register(probe()) };observe("SR03")
        close.close();observe("SR04")
        val next=registry.register(probe(health=listOf("probe")))
        old.set(Health("error","late"));assertEquals("starting",board.all["probe"]!!.state)
        close.close();assertNotNull(registry.kind("probe"))
        next.close();runtime.release()
        System.getProperty("sourceRegistryEvidence")?.let { target->
            File(target).mkdirs();File(target,"registration.json").writeText(JSONObject().put("trace",JSONArray(trace)).toString(2))
        }
    }
    @Test fun reservedHealthAndRegistrationCallbackFailureReleaseAllClaims() {
        val board=HealthBoard()
        val registry=SourceRegistry({SuperAgentSettings()},board,registered={error("registration failed")})
        assertThrows(IllegalStateException::class.java) { registry.register(probe(health=listOf("sync:probe"))) }
        assertThrows(IllegalStateException::class.java) { registry.register(probe(health=listOf("probe"))) }
        assertNull(registry.kind("probe"));assertTrue(board.all.isEmpty())
        board.claim("probe").release()
    }
    @Test fun policyParserReceivesTheSourcePartAndCannotReplaceAdmissionRows() {
        val part=SourcePolicy(allowed=listOf(AllowedSender("alice")),admission=mapOf("room" to AdmissionRow("inferred")),extra=mapOf("syncChat" to "team"))
        val registry=SourceRegistry({SuperAgentSettings(policy=PolicyConfig(sources=mapOf("probe" to part)))})
        registry.register(probe().copy(parsePolicy={ raw->
            assertFalse(raw.containsKey("admission"))
            raw+mapOf("allowed" to (raw["allowed"] ?: emptyList<Any>()),"syncChat" to (raw["syncChat"] ?: ""))
        }))
        assertEquals(part,registry.policyPart("probe"))
        assertEquals(part,registry.validatePolicy(mapOf("probe" to part)).getValue("probe"))
        assertEquals(part,registry.validatePolicy(mapOf("missing" to part)).getValue("missing"))
        assertNull(registry.policyPart("missing"))
    }
    @Test fun searchesAndEnvironmentDeclarationsPreserveRegistrationAndEnabledRules() {
        val registry=SourceRegistry({SuperAgentSettings(sources=mapOf("beta" to SourceInstance(false)))})
        val environment=SourceEnvironment(listOf(VariableSpec("PATH",Localized("路径","Path")))) { _,_->mapOf("PATH" to "fixture") }
        registry.register(probe("beta").copy(find={SourceSearch(listOf("thread"),listOf("term"))},environment=environment))
        registry.register(probe("alpha").copy(find={SourceSearch(listOf("thread","second"),listOf("term","other"))},environment=environment))
        assertEquals(SourceSearch(listOf("thread","second"),listOf("term","other")),registry.find("request"))
        assertEquals(listOf("alpha","beta"),registry.declarations().map { it.first })
        assertEquals(listOf("alpha"),registry.environments().map { it.first.kind })
    }
}
