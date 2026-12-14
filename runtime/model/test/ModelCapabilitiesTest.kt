package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor

class ModelCapabilitiesTest {
    @Test fun publicChoicesAndAdmissionUseTheSameSnapshot() {
        var now=0L
        var probes=0
        var fail=false
        val access=object: LocalModelAccess {
            override val provider="local"
            override val name="test"
            override val defaultModel="reader"
            override val locked=false
            override val installed=true
            override val unavailable="offline"
            override fun open(model:String):ModelSession=error("discovery must not open a turn")
            override fun validate(model:String,effort:String?)=Unit
            override fun discover(signal:CancelSignal):DiscoveredModels {
                probes++
                if (fail) error("temporary error")
                return DiscoveredModels("ready",mapOf("writer" to ModelCapabilities.received(listOf("text"),"discovered"),
                    "reader" to ModelCapabilities.received(listOf("text","image","audio"),"discovered")))
            }
        }
        val catalog=LocalModelCatalog(access){ now }
        val queue=mutableListOf<Runnable>()
        val executor=Executor { queue.add(it) }
        fun refresh()=catalog.refresh(executor,CancelSignal())
        assertEquals("unknown",catalog.choices().getJSONObject(0).getString("login"))
        assertEquals(0,probes)
        repeat(30){refresh()}
        assertTrue(catalog.refreshing)
        queue.removeAt(0).run()
        assertTrue(queue.isEmpty())
        repeat(30){refresh()}
        assertTrue(queue.isEmpty())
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
        now+=20_000_000_000
        fail=true
        refresh()
        queue.single().run()
        assertEquals(2,probes)
        assertFalse(catalog.refreshing)
        assertEquals("unknown",catalog.choices().getJSONObject(0).getString("login"))
        assertThrows(ModelFailure::class.java){catalog.capabilities("reader").check(photo)}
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
