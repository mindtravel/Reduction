package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelSession
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LocalModelCatalogEffortTest {
    private class Opened(val model: String, val directory: File?, val effort: String?)

    private val opened = mutableListOf<Opened>()
    private val access = object : SubscriptionModelPlugin {
        override val provider = "local-program"
        override val name = "test"
        override val defaultModel = ""
        override val locked = false
        override val installed = true
        override val unavailable = "offline"
        override val runsWholeTask = true
        override fun discover(signal: CancelSignal) = DiscoveredModels("ready")
        override fun validate(model: String, effort: String?) = Unit
        override fun open(model: String, capabilities: ModelCapabilities): ModelSession = error("needs a folder")
        override fun open(model: String, capabilities: ModelCapabilities, directory: File?, effort: String?): ModelSession {
            opened += Opened(model, directory, effort)
            return object : ModelSession by NoSession {}
        }
    }

    @Test fun theChosenEffortTravelsWithTheProfileToTheOpenedSession() {
        val catalog = LocalModelCatalog(access)
        val plain = catalog.profile("local-program", "agent")
        val high = catalog.profile("local-program", "agent:model", "high")
        assertNull(catalog.effort(plain))
        assertEquals("high", catalog.effort(high))
        assertEquals("agent:model", high.model())
        // A changed effort is a changed selection, so the running session is reopened with it.
        assertNotEquals(high, catalog.profile("local-program", "agent:model", "low"))
        assertEquals(high, catalog.profile("local-program", "agent:model", "high"))
        // Another provider's selection carries no effort for this program.
        assertNull(catalog.effort(catalog.profile("other", "agent", "high")))
        val folder = File(System.getProperty("java.io.tmpdir"))
        val session = catalog.open(high.model(), folder, catalog.effort(high))
        assertTrue(session.runsWholeTask)
        assertEquals("high", opened.single().effort)
        assertEquals(folder, opened.single().directory)
    }

    @Test fun aProgramThatTakesNoEffortIgnoresIt() {
        var plain: String? = null
        val program = object : SubscriptionModelPlugin {
            override val provider = "plain-program"
            override val name = "plain"
            override val defaultModel = ""
            override val locked = false
            override val installed = true
            override val unavailable = "offline"
            override fun discover(signal: CancelSignal) = DiscoveredModels("ready")
            override fun validate(model: String, effort: String?) = Unit
            override fun open(model: String, capabilities: ModelCapabilities): ModelSession {
                plain = model; return object : ModelSession by NoSession {}
            }
        }
        // The interface's default drops the effort and opens as before.
        LocalModelCatalog(program).open("m", null, "high")
        assertEquals("m", plain)
    }

    private object NoSession : ModelSession {
        override val binding: com.mindtravel.reduction.runtime.api.model.ModelBinding get() = error("unused")
        override fun negotiate(input: com.mindtravel.reduction.runtime.api.model.ModelInput): com.mindtravel.reduction.runtime.api.model.ModelPlan = error("unused")
        override fun stream(input: com.mindtravel.reduction.runtime.api.model.ModelInput,
                            emit: (com.mindtravel.reduction.runtime.api.model.ChatStreamEvent) -> Unit): Unit = error("unused")
        override fun importContinuation(value: com.mindtravel.reduction.runtime.api.model.ModelContinuation) = Unit
        override fun exportContinuation(): com.mindtravel.reduction.runtime.api.model.ModelContinuation? = null
        override fun close() = Unit
    }
}
