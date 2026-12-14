package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.util.concurrent.Executor

class ModelCapabilitiesTest {
    @Test fun publicChoicesAndAdmissionUseTheSameSnapshot() {
        var probes=0
        var fail=false
        var program="v1"
        val access=object: LocalModelAccess {
            override val provider="local"
            override val name="test"
            override val defaultModel="reader"
            override val locked=false
            override val installed=true
            override val unavailable="offline"
            override val programKey get()=program
            override fun open(model:String, capabilities:ModelCapabilities):ModelSession=error("discovery must not open a turn")
            override fun validate(model:String,effort:String?)=Unit
            override fun discover(signal:CancelSignal):DiscoveredModels {
                probes++
                if (fail) error("temporary error")
                return DiscoveredModels("ready",mapOf("writer" to ModelCapabilities.received(listOf("text"),"discovered"),
                    "reader" to ModelCapabilities.received(listOf("text","image","audio"),"discovered")),"account-a","codex-1.2")
            }
        }
        val catalog=LocalModelCatalog(access)
        val queue=mutableListOf<Runnable>()
        val executor=Executor { queue.add(it) }
        fun refresh()=catalog.refresh(executor,CancelSignal())
        assertEquals("unknown",catalog.choices().getJSONObject(0).getString("login"))
        assertEquals(0,probes)
        val first=refresh()
        assertSame(first,refresh())
        assertTrue(catalog.refreshing)
        queue.removeAt(0).run()
        assertTrue(first.isDone)
        assertFalse(catalog.refreshing)
        assertTrue(catalog.cacheKey.contains("account-a") && catalog.cacheKey.contains("codex-1.2") && catalog.cacheKey.contains("v1"))
        val options=catalog.choices()
        assertEquals(2,options.length())
        assertEquals("reader",options.getJSONObject(0).getString("model"))
        val photo=ModelInput(listOf(ChatMessage(Role.USER,"看图",images=listOf(ChatImage("screen","image/png","YQ==")))),emptyList())
        for(i in 0..1) {
            val option=options.getJSONObject(i)
            val caps=catalog.capabilities(option.getString("model"))
            assertTrue(option.getJSONObject("capabilities").similar(caps.toJson()))
            assertEquals(i==0,runCatching { caps.check(photo) }.isSuccess)
            assertFalse(ModelContent.AUDIO in caps.inputs)
            assertThrows(ModelFailure::class.java){caps.check(photo.copy(requiredOutput=ModelContent.IMAGE))}
        }
        program="v2"
        assertEquals(ModelCapabilities.unknown,catalog.capabilities("reader"))
        val changed=refresh()
        queue.removeAt(0).run()
        assertTrue(changed.isDone)
        assertTrue(catalog.cacheKey.contains("v2"))
        assertTrue(ModelContent.IMAGE in catalog.capabilities("reader").inputs)
        fail=true
        val retry=refresh()
        queue.single().run()
        assertTrue(retry.isDone)
        assertEquals(3,probes)
        assertFalse(catalog.refreshing)
        assertEquals("ready",catalog.choices().getJSONObject(0).getString("login"))
        assertTrue(ModelContent.IMAGE in catalog.capabilities("reader").inputs)
    }
    @Test fun singleResolverDefinesPresetAndDiscoveredCapabilities() {
        val model="deepseek-flash"
        val endpoint="https://api.deepseek.com"
        val resolved=ModelCapabilities.resolve("deepseek",model,endpoint)
        assertTrue(ModelContent.IMAGE in resolved.inputs)
        assertEquals(resolved,ModelSelections.capabilities("deepseek",model,endpoint))
        assertEquals(ModelCapabilities.unknown,ModelCapabilities.resolve("deepseek","other",endpoint))
        assertEquals(ModelCapabilities.unknown,ModelCapabilities.resolve("deepseek",model,"https://example.invalid"))
        val local=ModelCapabilities.received(listOf("text","audio","image"),"discovered")
        val merged=ModelCapabilities.resolve("local",model,"",local)
        assertEquals(setOf(ModelContent.TEXT,ModelContent.IMAGE),merged.inputs)
        assertEquals(setOf(ModelContent.TEXT),merged.outputs)
        val projected=ModelCapabilities.publicView(JSONObject().put("inputs",org.json.JSONArray(listOf("text","audio","image")))
            .put("outputs",org.json.JSONArray(listOf("text","image"))).put("tools",true).put("source","discovered"))
        assertEquals(merged.toJson().toString(),projected.toString())
    }
    @Test fun taskModelRolesFilterAndRedactInOnePlace() {
        val raw=JSONObject()
            .put("privateRole",JSONObject().put("provider","deepseek").put("model","secret"))
            .put("assistant",JSONObject().put("provider","fixture").put("model","assistant-model")
                .put("configured",true).put("revision",9).put("credential","private")
                .put("capabilities",JSONObject().put("inputs",org.json.JSONArray(listOf("text","image","private")))
                    .put("outputs",org.json.JSONArray(listOf("text","image"))).put("tools",true).put("source","discovered").put("path","private")))
            .put("worker",JSONObject().put("provider","fixture").put("model","bad/model/with/slashes")
                .put("configured",true))
        val parsed=requireNotNull(TaskModelRoles.parse(raw))
        assertEquals(setOf("assistant"),parsed.keySet())
        val assistant=parsed.getJSONObject("assistant")
        assertEquals(setOf("provider","model","configured","revision","capabilities"),assistant.keySet())
        assertEquals(2,assistant.getJSONObject("capabilities").getJSONArray("inputs").length())
        assertEquals(1,assistant.getJSONObject("capabilities").getJSONArray("outputs").length())
        assertFalse(parsed.toString().contains("private"))
        assertEquals(parsed.toString(),TaskModelRoles.parse(parsed).toString())
        assertNull(TaskModelRoles.parse(null))
    }
    @Test fun officialCapabilityCannotLeakToAnUnrelatedEndpointOrModel() {
        val model="deepseek-flash"
        val endpoint="https://api.deepseek.com"
        assertTrue(ModelContent.IMAGE in ModelSelections.capabilities("deepseek",model,endpoint).inputs)
        assertEquals(ModelCapabilities.unknown,ModelSelections.capabilities("deepseek","other",endpoint))
        assertEquals(ModelCapabilities.unknown,ModelSelections.capabilities("deepseek",model,"https://example.invalid"))
        assertThrows(ModelFailure::class.java) { ChatImage.toolBatch(List(9){ ChatImage("img","image/png","AA==") }) }
    }
}
