package com.mindtravel.reduction.runtime.lifecycle.model

import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ModelLoop
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SelectingModelSessionTest {
    private val first = RoleModelProfile("first", emptyMap())
    private val second = RoleModelProfile("second", emptyMap())
    private fun evidence(name: String, vararg steps: JSONObject) {
        evidenceDirectory.mkdirs()
        File(evidenceDirectory, "model-$name.json").writeText(JSONObject().put("trace", JSONArray(steps.toList())).toString(2))
    }
    private fun step(event: String, state: String, current: String, requests: Int, allClosed: Boolean) =
        JSONObject().put("event", event).put("state", state).put("model", current).put("requests", requests).put("allClosed", allClosed)
    private class Model(val name: String, private val events: MutableList<String>,
                        override val binding: ModelBinding = ModelBinding(name, "model", name)) : ModelSession {
        var closed = false
        var failClose = false
        val requests = mutableListOf<ModelInput>()
        val imported = mutableListOf<ModelContinuation>()
        var script: (ModelInput, (ChatStreamEvent) -> Unit) -> Unit = { _, emit ->
            emit(ChatStreamEvent.Content(name)); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
        }
        override fun negotiate(input: ModelInput): ModelPlan {
            check(!closed); events.add("negotiate:$name"); return ModelPlan(ToolEnforcement.AUTO)
        }
        override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
            check(!closed); requests.add(input); events.add("stream:$name"); script(input, emit)
        }
        override fun importContinuation(value: ModelContinuation) { require(value.binding == binding); imported.add(value) }
        override fun exportContinuation() = ModelContinuation(binding, "opaque:$name")
        override fun close() { events.add("close:$name"); if (failClose) error("close failed"); closed = true }
    }
    @Test fun aModelSelectingToolChangesTheNextActualRequestWithoutRepeatingTheTool() {
        var selected = first
        val events = mutableListOf<String>()
        val models = mutableListOf<Model>()
        var toolCalls = 0
        val tools = object : HarnessTools {
            override fun declarations() = listOf(ToolSpec("select_model", "Select the second configured model", emptyList()))
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                toolCalls++; selected = second; events.add("selected"); return HarnessToolResult("Selected second", true)
            }
        }
        SelectingModelSession({ selected }, { profile ->
            Model(profile.plugin, events).also { model ->
                models.add(model)
                if (profile == first) model.script = { _, emit ->
                    emit(ChatStreamEvent.ToolCallDelta(0, "selection", "select_model", "{}"))
                    emit(ChatStreamEvent.Finished("tool_calls")); emit(ChatStreamEvent.Done)
                }
            }
        }, {}).use { session ->
            val answer = ModelLoop(session, tools).run(ModelInput(listOf(ChatMessage(Role.USER, "Continue using the selected model")), emptyList()))
            assertEquals("second", answer)
            assertEquals(1, toolCalls)
            assertEquals(listOf("negotiate:first", "stream:first", "selected", "close:first", "negotiate:second", "stream:second"), events)
            assertTrue(models[0].closed)
            assertEquals(listOf("Selected second"), models[1].requests.single().messages.filter { it.role == Role.TOOL }.map { it.content })
            assertTrue(models[1].imported.isEmpty())
            assertEquals(ModelBinding("second", "model", "second"), session.binding)
        }
        assertTrue(models.all { it.closed })
    }
    @Test fun anAlreadyNegotiatedRequestKeepsItsModelWhenSettingsChangeBeforeStreaming() {
        var selected = first
        val events = mutableListOf<String>()
        val models = mutableListOf<Model>()
        val trace = mutableListOf<JSONObject>()
        SelectingModelSession({ selected }, { Model(it.plugin, events).also(models::add) }, {}).use { session ->
            val input = ModelInput(emptyList(), emptyList())
            session.negotiate(input)
            selected = second
            session.stream(input) {}
            assertEquals(1, models.size); assertEquals(1, models.single().requests.size)
            trace.add(step("MR01", "Ready", session.binding.provider, models.sumOf { it.requests.size }, models.all { it.closed }))
            session.negotiate(input); session.stream(input) {}
            assertEquals(2, models.size); assertTrue(models.first().closed)
            assertEquals(1, models.last().requests.size)
            trace.add(step("MR02", "Ready", session.binding.provider, models.sumOf { it.requests.size }, models.all { it.closed })
                .put("previousClosed", models.first().closed))
        }
        trace.add(step("MR04", "Closed", models.last().binding.provider, models.sumOf { it.requests.size }, models.all { it.closed }))
        evidence("requests", *trace.toTypedArray())
    }
    @Test fun opaqueContinuationTransfersOnlyAcrossExactlyMatchingBindings() {
        var selected = first
        val events = mutableListOf<String>()
        val models = mutableListOf<Model>()
        val binding = ModelBinding("provider", "model", "same-effective-config")
        SelectingModelSession({ selected }, { Model(it.plugin, events, binding).also(models::add) }, {}).use { session ->
            selected = second; session.negotiate(ModelInput(emptyList(), emptyList()))
            assertEquals("opaque:first", models.last().imported.single().payload)
            assertEquals(binding, models.last().imported.single().binding)
            assertTrue(models.first().closed)
        }
    }
    @Test fun failedReplacementNeverSilentlyStreamsUsingThePreviousConfiguration() {
        var selected = first
        val old = Model("first", mutableListOf())
        val trace = mutableListOf<JSONObject>()
        SelectingModelSession({ selected }, { check(it == first) { "New role model is not configured" }; old }, {}).use { session ->
            selected = second
            assertThrows(IllegalStateException::class.java) { session.negotiate(ModelInput(emptyList(), emptyList())) }
            assertTrue(old.requests.isEmpty()); assertFalse(old.closed)
            trace.add(step("MR03", "Ready", session.binding.provider, old.requests.size, old.closed))
        }
        assertTrue(old.closed)
        trace.add(step("MR04", "Closed", old.binding.provider, old.requests.size, old.closed))
        evidence("refused", *trace.toTypedArray())
    }
    @Test fun failedOldCleanupClosesTheUnpublishedReplacementAndAuthorizationPrecedesOpening() {
        var opened = 0
        assertThrows(SecurityException::class.java) {
            SelectingModelSession({ first }, { opened++; Model("forbidden", mutableListOf()) }, { throw SecurityException("revoked") })
        }
        assertEquals(0, opened)
        var selected = first
        val events = mutableListOf<String>()
        val old = Model("first", events).also { it.failClose = true }
        val replacement = Model("second", events)
        val session = SelectingModelSession({ selected }, { if (it == first) old else replacement }, {})
        selected = second
        assertThrows(IllegalStateException::class.java) { session.negotiate(ModelInput(emptyList(), emptyList())) }
        assertTrue(replacement.closed); assertTrue(replacement.requests.isEmpty())
        assertEquals(listOf("close:first", "close:second"), events)
        val failed = step("MR05", "Failed", session.binding.provider, old.requests.size + replacement.requests.size, old.closed && replacement.closed)
            .put("replacementClosed", replacement.closed)
        old.failClose = false; session.close(); assertTrue(old.closed)
        evidence("cleanup", failed, step("MR06", "Closed", old.binding.provider, old.requests.size + replacement.requests.size, old.closed && replacement.closed))
    }
    @Test fun closeFailureCannotTurnTheNextCloseIntoAFakeSuccess() {
        val actual = Model("first", mutableListOf()).also { it.failClose = true }
        val session = SelectingModelSession({ first }, { actual }, {})
        assertThrows(IllegalStateException::class.java) { session.close() }
        assertFalse(actual.closed)
        assertThrows(IllegalStateException::class.java) { session.close() }
        actual.failClose = false
        session.close()
        assertTrue(actual.closed)
        session.close()
    }
    @Test fun failedReplacementCleanupRemainsOwnedUntilBothModelsActuallyClose() {
        var selected=first
        val old=LiveModelCleanupProbe("old-role")
        val replacement=LiveModelCleanupProbe("unpublished-role")
        val session=SelectingModelSession({selected},{if(it==first)old else replacement},{})
        val trace=mutableListOf<JSONObject>()
        try {
            selected=second
            assertThrows(ModelFailure::class.java){session.negotiate(ModelInput(emptyList(),emptyList()))}
            assertTrue(old.resource.isAlive);assertTrue(replacement.resource.isAlive)
            trace+=step("MR05","Failed",session.binding.provider,0,false).put("replacementClosed",false)
            old.allowClose.set(true)
            assertThrows("MR05: unpublished model with failed cleanup must remain owned",ModelFailure::class.java){session.close()}
            assertFalse(old.resource.isAlive);assertTrue(replacement.resource.isAlive)
            trace+=step("MR07","Failed",session.binding.provider,0,false).put("replacementClosed",false)
            replacement.allowClose.set(true);session.close()
            assertFalse(old.resource.isAlive);assertFalse(replacement.resource.isAlive)
            trace+=step("MR06","Closed",session.binding.provider,0,true).put("replacementClosed",true)
            evidence("double-cleanup",*trace.toTypedArray())
        } finally {old.forceClose();replacement.forceClose();session.close()}
    }

    companion object {
        private val evidenceDirectory: File = Files.createTempDirectory("model-selection-evidence").toFile()

        // Verify the documented model-selection state machine here instead of leaving a
        // receipt for a second Gradle task to read.
        @JvmStatic @AfterClass fun verifyEvidence() {
            try {
                val assets = File(requireNotNull(System.getProperty("reduction.webAssets")))
                val repository = assets.parentFile.parentFile.parent
                val process = ProcessBuilder("node",
                    File(repository, "dev/checks/plugin/model/verify-model-selection.mjs").path,
                    evidenceDirectory.path, File(evidenceDirectory, "verified.json").path)
                    .redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (process.waitFor() != 0) fail("Model selection state machine check failed:\n$output")
            } finally {
                evidenceDirectory.deleteRecursively()
            }
        }
    }
}

/** A failed close leaves a real resource alive for the next assertion. */
private class LiveModelCleanupProbe(name: String) : ModelSession {
    override val binding = ModelBinding(name, "fixture", name)
    val allowClose = AtomicBoolean(false)
    private val release = CountDownLatch(1)
    private val entered = CountDownLatch(1)
    val resource = Thread({ entered.countDown(); release.await() }, "owned-model-resource-$name")
        .apply { isDaemon = true; start() }
    init { check(entered.await(5, TimeUnit.SECONDS)) }
    override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.AUTO)
    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) { error("Cleanup probe must not stream") }
    override fun importContinuation(value: ModelContinuation) {}
    override fun exportContinuation(): ModelContinuation? = null
    override fun close() {
        if (!resource.isAlive) return
        if (!allowClose.get()) throw ModelFailure(ModelFailureKind.CLEANUP_FAILED, "Owned model resource release is unconfirmed")
        release.countDown(); resource.join(5_000)
        check(!resource.isAlive) { "Owned model resource is still alive" }
    }
    fun forceClose() { allowClose.set(true); close() }
}
