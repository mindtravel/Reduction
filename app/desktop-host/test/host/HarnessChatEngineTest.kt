package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessPlugin
import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class HarnessChatEngineTest {
    private class CountingEngine(private val name: String) : ChatEngine {
        val requests = mutableListOf<String>()
        override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
            requests += name
        }
    }

    private class TestPlugin(private val engine: ChatEngine?) : DesktopHarnessPlugin {
        override val id = "test-harness"
        override fun create(context: PluginContext): DesktopTaskHarness = error("create is not used")
        override fun conversation(): ChatEngine? = engine
    }

    private val registry = ToolRegistry(emptyList())
    private val request = ChatRequest("", "test", emptyList(), emptyList(), turnId = "turn")

    @Test fun theSelectedHarnessConversationEngineAnswersTheTurn() {
        val conversation = CountingEngine("conversation")
        val fallback = CountingEngine("fallback")
        val plugin = TestPlugin(conversation)
        HarnessChatEngine({ plugin }, fallback).run(request, registry, SilentCallbacks)
        assertEquals(listOf("conversation"), conversation.requests)
        assertEquals(emptyList<String>(), fallback.requests)
    }

    @Test fun noConversationEngineFallsBackToTheHostEngine() {
        val fallback = CountingEngine("fallback")
        val plugin = TestPlugin(null)
        HarnessChatEngine({ plugin }, fallback).run(request, registry, SilentCallbacks)
        assertEquals(listOf("fallback"), fallback.requests)
    }

    @Test fun aTurnReadsTheHarnessSelectedForThatRun() {
        val first = CountingEngine("first")
        val second = CountingEngine("second")
        val fallback = CountingEngine("fallback")
        var plugin: DesktopHarnessPlugin = TestPlugin(first)
        val engine = HarnessChatEngine({ plugin }, fallback)
        engine.run(request, registry, SilentCallbacks)
        plugin = TestPlugin(second)
        engine.run(request, registry, SilentCallbacks)
        assertEquals(listOf("first"), first.requests)
        assertEquals(listOf("second"), second.requests)
    }

    private object SilentCallbacks : ChatCallbacks {
        override fun onToken(text: String) = Unit
        override fun onToolStarted(name: String, summary: String, arguments: String) = Unit
        override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) = Unit
        override fun onCompleted(text: String) = Unit
        override fun onFailed(message: String) = Unit
    }
}
