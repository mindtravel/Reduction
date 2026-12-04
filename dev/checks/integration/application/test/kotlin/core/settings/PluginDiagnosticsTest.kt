package com.mindtravel.reduction.checks.application.core.settings

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.loading.settings.PluginConfigurationReceipts

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginDiagnosticsTest {
    @get:Rule val temporary=TemporaryFolder()
    @Test fun registryPassesTheActualCallContextToASeparateLinkedPluginTrace() {
        val log=DiagnosticLog(temporary.newFolder())
        try {
            val packages=CapabilityPackages(temporary.newFolder(),diagnosticLog={log})
            val manifest=JSONObject().put("apiVersion",1).put("id","ext-linked").put("kind","tool")
                .put("version",1).put("name","Linked").put("description","fixture")
                .put("provider",JSONObject().put("tool","ext_linked").put("before","[").put("after","]"))
            packages.install(manifest,false);packages.enable("ext-linked",true)
            val parent=log.span("plugin-parent","tool-fixture",JSONObject().put("conversationId","conversation-real-fixture").put("originMessageId","message-real-fixture"))
            parent.event("trace.started",JSONObject().put("profile","system").put("profileVersion",2)
                .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
            val registry=com.mindtravel.reduction.runtime.tool.registry.ToolRegistry(packages.tools(),diagnostic=parent)
            assertEquals("[linked]",registry.executeWithOutcome("ext_linked","{\"text\":\"linked\"}",modelCallId="actual-model-call").text)
            val parentRows=log.readTrace(parent.traceId).let { rows -> (0 until rows.length()).map(rows::getJSONObject) }
            val linked=parentRows.single { it.getString("eventType")=="tool.plugin.linked" }
            val payload=JSONObject(log.readEvidence(linked.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            val child=log.readTrace(payload.getString("pluginTraceId"))
            val started=child.getJSONObject(0)
            assertNotEquals(parent.traceId,started.getString("traceId"))
            assertTrue(started.isNull("parentSpanId"))
            val link=started.getJSONArray("links").getJSONObject(started.getJSONArray("links").length()-1)
            assertEquals(parent.traceId,link.getString("traceId"));assertEquals(linked.getString("spanId"),link.getString("spanId"))
            assertEquals("plugin_invocation",link.getString("relation"))
            assertEquals(payload.getString("executionCallId"),started.getJSONObject("businessRefs").getString("executionCallId"))
            assertEquals("actual-model-call",started.getJSONObject("businessRefs").getString("modelCallId"))
            assertEquals("message-real-fixture",started.getJSONObject("businessRefs").getString("originMessageId"))
        } finally { log.close() }
    }
    @Test fun configurationReadbackDoesNotPretendThePluginRanAndStaleInvocationIsRecorded() {
        val folder=temporary.newFolder(); val log=DiagnosticLog(temporary.newFolder())
        val packages=CapabilityPackages(folder,diagnosticLog={log})
        fun events()=log.traceIds().flatMap { id -> log.readTrace(id).let { rows -> (0 until rows.length()).map { i ->
            rows.getJSONObject(i).let { it to JSONObject(log.readEvidence(it.getJSONObject("dataRef")).toString(Charsets.UTF_8)) }
        } } }
        val manifest=JSONObject().put("apiVersion",1).put("id","ext-observed").put("kind","tool")
            .put("version",1).put("name","Observed").put("description","fixture")
            .put("provider",JSONObject().put("tool","ext_observed").put("before","[").put("after","]"))
        try {
            packages.install(manifest,false);packages.enable("ext-observed",true)
            assertTrue(CapabilityPackages(folder).installed().single().enabled)
            val stored=JSONObject(File(folder,"capability-packages-v1.json").readText())
            val saves=events().filter { it.first.getString("eventType")=="plugin.configuration.saved" }
            assertEquals(2,saves.size)
            // traceIds is an identity-sorted inventory, not a chronological operation list.
            val saved=saves.single { it.second.getString("action")=="enable" }
            assertTrue("The enable receipt must contain the independently read enabled state",stored.similar(saved.second.getJSONObject("state")))
            assertEquals(PluginConfigurationReceipts.digest(File(folder,"capability-packages-v1.json").readBytes()),
                saved.second.getString("configurationSha256"))
            fun request(row: Pair<JSONObject,JSONObject>)=JSONObject().put("eventType",row.first.getString("eventType"))
                .put("eventId",row.first.getString("eventId")).put("businessRefs",row.first.getJSONObject("businessRefs"))
                .put("dataRef",row.first.getJSONObject("dataRef")).put("data",row.second)
            assertTrue(PluginConfigurationReceipts.businessEvidence(folder,request(saved)).getBoolean("verified"))
            assertFalse(events().any { it.first.getString("eventType")=="plugin.ready" })
            val tool=packages.tools().single()
            assertEquals("[input]",tool.execute("{\"text\":\"input\"}"))
            assertEquals(1,events().count { it.first.getString("eventType")=="plugin.ready" })
            packages.enable("ext-observed",false)
            assertTrue("Old committed state remains independently verifiable after another configuration change",
                PluginConfigurationReceipts.businessEvidence(folder,request(saved)).getBoolean("verified"))
            assertThrows(IllegalStateException::class.java) { tool.execute("{\"text\":\"late\"}") }
            assertEquals(1,events().count { it.first.getString("eventType")=="plugin.failed" })
            assertEquals(1,events().count { it.first.getString("eventType")=="plugin.ready" })
            val before=File(folder,"capability-packages-v1.json").readBytes()
            assertThrows(IllegalArgumentException::class.java) { packages.enable("ext-observed",true,"wrong-digest") }
            assertArrayEquals(before,File(folder,"capability-packages-v1.json").readBytes())
            assertTrue(events().any { it.first.getString("eventType")=="plugin.configuration.failed" })
        } finally { log.close() }
    }
}
