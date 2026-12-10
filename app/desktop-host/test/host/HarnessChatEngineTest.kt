package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class HarnessChatEngineTest {
    private class CountingEngine(private val name: String) : ChatEngine {
        val requests = mutableListOf<String>()
        override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
            requests += name
        }
    }

    /** A harness instance carries its own engine; the plugin is not consulted here. */
    private class TestHarness(private val engine: ChatEngine?) : DesktopTaskHarness {
        override fun conversation(): ChatEngine? = engine
        override fun bindAssistant(origin: DispatchOrigin?, turn: String, access: AssistantWorkspaceAccess,
                                   target: String, notify: Boolean, authority: WorkspaceAuthorization?)
            : AssistantToolsBinding = error("not used")
        override fun scope(project: String): String = error("not used")
        override fun workspaces(): JSONObject = error("not used")
        override fun read(project: String, query: String?, offset: Long): JSONObject = error("not used")
        override fun change(project: String, id: String, action: String, expectedScope: String?,
                            authority: WorkspaceAuthorization?): JSONObject = error("not used")
        override fun panel(request: WorkspacePanelRequest, authority: WorkspaceAuthorization?): JSONObject = error("not used")
        override fun openFolder(project: String) = Unit
        override fun questions(): JSONArray = error("not used")
        override fun ask(project: String, turn: String, prompt: String, choices: List<String>,
                         subjectContext: String): JSONObject = error("not used")
        override fun answer(args: JSONObject, origin: String, authority: WorkspaceAuthorization?): JSONObject = error("not used")
        override fun answerSource(version: String): String? = null
        override fun answerAuthorization(version: String): () -> Boolean = { false }
        override fun deliverQueuedAnswers() = Unit
        override fun pending(source: String): JSONArray = JSONArray()
        override fun acknowledge(source: String, id: String, receipt: JSONObject?): Boolean = false
        override fun refresh() = Unit
        override fun wake() = Unit
        override fun taskCounts(project: String): JSONObject = error("not used")
        override fun taskDetails(project: String, query: String?, offset: Long): JSONObject = error("not used")
        override fun close() = Unit
    }

    private val registry = ToolRegistry(emptyList())
    private val request = ChatRequest("", "test", emptyList(), emptyList(), turnId = "turn")

    @Test fun theSelectedHarnessConversationEngineAnswersTheTurn() {
        val conversation = CountingEngine("conversation")
        val fallback = CountingEngine("fallback")
        HarnessChatEngine({ TestHarness(conversation) }, fallback).run(request, registry, SilentCallbacks)
        assertEquals(listOf("conversation"), conversation.requests)
        assertEquals(emptyList<String>(), fallback.requests)
    }

    @Test fun noConversationEngineFallsBackToTheHostEngine() {
        val fallback = CountingEngine("fallback")
        HarnessChatEngine({ TestHarness(null) }, fallback).run(request, registry, SilentCallbacks)
        assertEquals(listOf("fallback"), fallback.requests)
    }

    @Test fun aTurnReadsTheHarnessSelectedForThatRun() {
        val first = CountingEngine("first")
        val second = CountingEngine("second")
        val fallback = CountingEngine("fallback")
        var harness: DesktopTaskHarness = TestHarness(first)
        val engine = HarnessChatEngine({ harness }, fallback)
        engine.run(request, registry, SilentCallbacks)
        harness.close()
        harness = TestHarness(second)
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
