package com.mindtravel.reduction.plugin.standard.voice.realtime

import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.runtime.api.audio.RealtimePlaybackClock
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Base64

/** Planned production API: see README.md. Missing GptRealtimeSession is an intentional compile RED. */
class GptRealtimeSessionContractTest {
    @Test fun missingCredentialCannotOpenSocketOrMicrophone() = Rig(apiKey = "").use { r ->
        r.session.connect()
        assertFalse(r.session.isReady)
        assertFalse(r.session.beginTurn("no-credential"))
        assertTrue(r.network.requests.isEmpty())
        assertEquals(0, r.mic.starts)
    }

    @Test fun configurationEchoMustPrecedeMicrophoneOwnership() = Rig().use { r ->
        r.session.connect()
        assertFalse(r.session.beginTurn("too-early"))
        r.socket.listener.onOpen()
        r.socket.receive("sessionCreated")
        assertFalse(r.session.isReady)
        assertFalse(r.session.beginTurn("before-config-ack"))
        assertEquals(0, r.mic.starts)
        val request = r.network.requests.single()
        assertEquals(DesktopDefaults.localApi("realtime") + "?model=gpt-realtime-2.1", request.url)
        assertEquals("Bearer " + SECRET, request.headers["Authorization"])
        assertFalse(request.headers.keys.any { it.equals("OpenAI-Beta", true) })
        val config = r.socket.sent("session.update").single().getJSONObject("session")
        assertEquals("realtime", config.getString("type"))
        assertEquals(listOf("audio"), config.getJSONArray("output_modalities").toList())
        for (side in listOf("input", "output")) {
            val format = config.getJSONObject("audio").getJSONObject(side).getJSONObject("format")
            assertEquals("audio/pcm", format.getString("type"))
            assertEquals(24000, format.getInt("rate"))
        }
        assertTrue(config.getJSONObject("audio").getJSONObject("input").isNull("turn_detection"))
        assertFalse(config.has("input_audio_format"))
        r.socket.receive("sessionUpdated")
        assertTrue(r.session.isReady)
        assertTrue(r.session.beginTurn("turn-1"))
        assertEquals(1, r.mic.starts)
    }

    @Test fun wrongConfigEchoDoesNotBecomeReady() = Rig().use { r ->
        r.openWithoutEcho()
        val wrong = wire("sessionUpdated")
        wrong.getJSONObject("session").getJSONObject("audio").getJSONObject("input")
            .put("turn_detection", JSONObject().put("type", "server_vad"))
        r.socket.receive(wrong)
        assertFalse(r.session.isReady)
        assertFalse(r.session.beginTurn("turn-1"))
        assertEquals(0, r.mic.starts)
    }

    @Test fun inputStreamsAs24kPcmAndCommitAndCreateAreExactlyOnce() = Rig().use { r ->
        r.ready()
        assertTrue(r.session.beginTurn("turn-1"))
        r.mic.frame(ShortArray(1600) { 1200 })
        assertTrue("RT06 must send before release", r.socket.sent("input_audio_buffer.append").isNotEmpty())
        r.mic.frame(ShortArray(1600) { -1200 })
        r.session.finishTurn("turn-1")
        r.session.finishTurn("turn-1")
        val audio = r.socket.inputPcm()
        assertEquals(3200 * 3, audio.size)
        assertFalse(audio.take(4).toByteArray().contentEquals("RIFF".toByteArray()))
        assertTrue(decodePcm(audio).any { it > 0 })
        assertTrue(decodePcm(audio).any { it < 0 })
        assertEquals(1, r.socket.sent("input_audio_buffer.commit").size)
        assertTrue("RT08 waits for input commit receipt", r.socket.sent("response.create").isEmpty())
        r.socket.receive("inputCommitted")
        r.socket.receive("inputCommitted")
        assertEquals(1, r.socket.sent("response.create").size)
        assertEquals(1, r.host.facts.count { it.kind == GptRealtimeSession.FactKind.INPUT_COMMITTED })
        assertFalse(r.mic.running)
    }

    @Test fun emptyFinishReleasesCaptureWithoutCommitOrInference() = Rig().use { r ->
        r.ready(); assertTrue(r.session.beginTurn("empty"))
        r.session.finishTurn("empty")
        assertTrue(r.socket.sent("input_audio_buffer.commit").isEmpty())
        assertTrue(r.socket.sent("response.create").isEmpty())
        assertTrue(r.mic.resourceReleased() == true)
        r.socket.receive(JSONObject().put("type", "input_audio_buffer.cleared").put("event_id", "s_empty_clear"))
        assertTrue(r.session.isReady)
        assertEquals(1, r.network.connections.size)
    }

    @Test fun cancellingUnsubmittedAudioNeverCommitsIt() = Rig().use { r ->
        r.ready(); assertTrue(r.session.beginTurn("cancelled"))
        r.mic.frame(ShortArray(320) { 800 })
        val clearsBefore = r.socket.sent("input_audio_buffer.clear").size
        r.session.cancelTurn("cancelled")
        r.session.cancelTurn("cancelled")
        assertTrue(r.socket.sent("input_audio_buffer.clear").size > clearsBefore)
        assertTrue(r.socket.sent("input_audio_buffer.commit").isEmpty())
        assertTrue(r.socket.sent("response.create").isEmpty())
        assertTrue(r.mic.resourceReleased() == true)
        r.socket.receive(JSONObject().put("type", "input_audio_buffer.cleared").put("event_id", "s_cancel_clear"))
        assertTrue(r.session.isReady)
        assertEquals(0, r.socket.closeRequests)
        assertTrue(r.session.beginTurn("after-cancel"))
        assertEquals(1, r.network.connections.size)
    }

    @Test fun unsolicitedResponseCannotAcquirePlaybackOrHistory() = Rig().use { r ->
        r.ready()
        r.socket.receive("responseCreated")
        r.socket.receive("outputItemAdded")
        r.socket.receive("audioDelta20ms")
        r.socket.receive("responseCompleted")
        assertEquals(0, r.output.starts)
        assertTrue(r.output.writes.isEmpty())
        assertTrue(r.host.calls.isEmpty())
        assertEquals(0, r.host.facts.count { it.kind == GptRealtimeSession.FactKind.RESPONSE_COMPLETED })
    }

    @Test fun currentAudioDeltaReachesSinkBeforeAnyDoneEvent() = Rig().use { r ->
        r.responding()
        r.socket.receive("audioDelta20ms")
        assertEquals(960, r.output.writes.sumOf { it.size })
        assertArrayEquals(Base64.getDecoder().decode(wire("audioDelta20ms").getString("delta")), r.output.writes.single())
        assertEquals(0, r.output.finishes)
        assertEquals(0, r.heardCount())
    }

    @Test fun audioAndResponseDoneDoNotClaimThatQueuedAudioWasHeard() = Rig().use { r ->
        r.responding(); r.socket.receive("audioDelta20ms")
        r.socket.receive("audioDone")
        r.socket.receive("responseCompleted")
        assertEquals(1, r.output.finishes)
        assertEquals(1, r.host.facts.count { it.kind == GptRealtimeSession.FactKind.RESPONSE_COMPLETED })
        assertEquals(0, r.heardCount())
        r.output.played = 480L
        r.output.drain()
        assertEquals(1, r.heardCount())
        r.output.drain()
        assertEquals("sink callback must not duplicate ledger receipt", 1, r.heardCount())
    }

    @Test fun interruptionTruncatesPlayed10msNotReceived20ms() = Rig().use { r ->
        r.responding(); r.socket.receive("audioDelta20ms")
        r.output.played = 240L
        val stopsBefore = r.output.stops
        r.session.interrupt()
        assertTrue(r.output.stops > stopsBefore)
        assertEquals(1, r.socket.sent("response.cancel").size)
        val truncate = r.socket.sent("conversation.item.truncate").single()
        assertEquals("item_assistant_01", truncate.getString("item_id"))
        assertEquals(0, truncate.getInt("content_index"))
        assertEquals(10, truncate.getInt("audio_end_ms"))
        assertEquals(0, r.heardCount())
        r.socket.receive("responseCancelled")
        r.socket.receive("itemTruncated10ms")
        assertTrue(r.session.isReady)
        assertEquals(0, r.socket.closeRequests)
        assertTrue(r.session.beginTurn("after-interrupt"))
        assertEquals(1, r.network.connections.size)
    }

    @Test fun unavailablePlaybackClockCannotFabricateAHeardPosition() = Rig().use { r ->
        r.responding(); r.socket.receive("audioDelta20ms")
        r.output.played = null
        r.session.interrupt()
        assertTrue(r.socket.sent("conversation.item.truncate").isEmpty())
        assertEquals(0, r.heardCount())
        assertTrue(r.diagnostics.any { it.event == "playback_clock_unavailable" })
        assertFalse(r.session.isReady)
        assertEquals(1, r.socket.closeRequests)
        assertTrue(r.host.facts.any { it.kind == GptRealtimeSession.FactKind.SESSION_FAILED })
    }

    @Test fun lateAudioForCancelledResponseCannotReviveTheSpeaker() = Rig().use { r ->
        r.responding(); r.socket.receive("audioDelta20ms")
        r.output.played = 240L
        r.session.interrupt()
        r.socket.receive("responseCancelled")
        val writes = r.output.writes.size
        val starts = r.output.starts
        r.socket.receive("audioDelta20ms")
        r.socket.receive("transcriptDone")
        r.socket.receive("responseCompleted")
        assertEquals(writes, r.output.writes.size)
        assertEquals(starts, r.output.starts)
        assertEquals(0, r.host.facts.count { it.kind == GptRealtimeSession.FactKind.RESPONSE_COMPLETED })
    }

    @Test fun previousConnectionCallbacksCannotChangeNewEpoch() = Rig().use { r ->
        r.responding()
        val old = r.socket
        old.listener.onFailure(IllegalStateException("offline"))
        old.listener.onClosed(1006, "offline")
        r.ready()
        assertTrue(r.session.isReady)
        val facts = r.host.facts.size
        val writes = r.output.writes.size
        old.receive("sessionUpdated")
        old.receive("audioDelta20ms")
        old.receive("functionArgumentsDone")
        old.listener.onFailure(IllegalStateException("stale error"))
        assertEquals(facts, r.host.facts.size)
        assertEquals(writes, r.output.writes.size)
        assertTrue(r.host.calls.isEmpty())
        assertTrue(r.session.isReady)
    }

    @Test fun cancelledFunctionArgumentsDoneNeverExecutesATool() = Rig().use { r ->
        r.toolResponding()
        val cancelled = wire("responseCancelled")
        cancelled.getJSONObject("response").put("id", "resp_tool_01")
        r.socket.receive(cancelled)
        r.socket.receive("functionArgumentsDone")
        r.socket.receive("toolItemDone")
        assertTrue(r.host.calls.isEmpty())
        assertEquals(0, r.host.effects)
        assertTrue(r.socket.toolOutputs().isEmpty())
    }

    @Test fun completedToolUsesHostAuthorizationOnceAndReturnsSameCallId() = Rig().use { r ->
        r.toolResponding()
        r.socket.receive("functionArgumentsDelta")
        assertTrue(r.host.calls.isEmpty())
        r.socket.receive("functionArgumentsDone")
        r.socket.receive("toolItemDone")
        assertTrue("RT10 requires completed response, not just arguments.done", r.host.calls.isEmpty())
        r.socket.receive("toolResponseCompleted")
        r.socket.receive("toolResponseCompleted")
        r.socket.receive("functionArgumentsDone")
        assertEquals(1, r.host.calls.size)
        assertEquals(1, r.host.authorizationChecks)
        assertEquals(1, r.host.effects)
        assertEquals("lookup_card", r.host.calls.single().name)
        assertEquals("fixture-card", r.host.calls.single().arguments["card_id"])
        val output = r.socket.toolOutputs().single().getJSONObject("item")
        assertEquals("call_fixture_01", output.getString("call_id"))
        assertEquals("合成测试卡片", JSONObject(output.getString("output")).getString("title"))
        assertEquals(1, r.socket.sent("response.create").size)
    }

    @Test fun revokedAuthorizationProducesNoToolEffectOrContinuation() = Rig().use { r ->
        r.toolResponding(); r.host.revoked = true
        r.socket.receive("functionArgumentsDone")
        r.socket.receive("toolItemDone")
        r.socket.receive("toolResponseCompleted")
        assertEquals(1, r.host.authorizationChecks)
        assertEquals(0, r.host.effects)
        assertTrue(r.socket.sent("response.create").isEmpty())
        assertFalse(r.session.isReady)
        assertTrue(r.host.facts.any { it.kind == GptRealtimeSession.FactKind.TOOL_DENIED })
    }

    @Test fun authorizationIsRecheckedAtHostExecutionAfterWaiting() = Rig().use { r ->
        r.toolResponding(); r.host.gate = CompletableDeferred()
        r.socket.receive("toolResponseCompleted")
        assertEquals(1, r.host.calls.size)
        assertEquals(0, r.host.effects)
        r.host.revoked = true
        r.host.gate!!.complete(Unit)
        assertEquals(1, r.host.authorizationChecks)
        assertEquals(0, r.host.effects)
        assertTrue(r.socket.sent("response.create").isEmpty())
    }

    @Test fun socketFailureStopsAndReleasesOwnedCaptureAndPlayback() = Rig().use { r ->
        r.ready(); assertTrue(r.session.beginTurn("turn-1"))
        r.mic.frame(ShortArray(320) { 900 })
        r.socket.listener.onFailure(IllegalStateException("connection failed"))
        assertFalse(r.session.isReady)
        assertFalse(r.mic.running)
        assertTrue(r.mic.resourceReleased() == true)
        assertTrue(r.output.stops > 0)
        assertEquals(1, r.socket.closeRequests)
        assertEquals(1, r.host.facts.count { it.kind == GptRealtimeSession.FactKind.SESSION_FAILED })
        r.socket.listener.onClosed(1006, "connection failed")
        assertEquals(1, r.socket.closeRequests)
    }

    @Test fun credentialsAreRedactedEvenWhenTransportEchoesThemInErrors() = Rig().use { r ->
        r.ready()
        r.socket.listener.onFailure(IllegalStateException("Authorization: Bearer " + SECRET + "; api_key=" + SECRET))
        assertTrue("failure must remain observable", r.diagnostics.isNotEmpty())
        assertTrue(r.host.facts.isNotEmpty())
        val observed = r.diagnostics.joinToString() + r.host.facts.joinToString()
        assertFalse(observed.contains(SECRET))
        assertFalse(observed.contains("Bearer " + SECRET))
    }

    @Test fun resamplingPreservesLengthAndPhaseAcrossIrregular16kChunks() {
        val input = ShortArray(1600) { ((it % 83 - 41) * 210).toShort() }
        fun captured(parts: List<Int>): ByteArray = Rig().use { r ->
            r.ready(); assertTrue(r.session.beginTurn("phase"))
            var offset = 0
            for (count in parts) { r.mic.frame(input.copyOfRange(offset, offset + count)); offset += count }
            assertEquals(input.size, offset)
            r.session.finishTurn("phase")
            r.socket.inputPcm()
        }
        val whole = captured(listOf(1600))
        val split = captured(listOf(1, 17, 319, 3, 641, 7, 612))
        assertEquals(4800, whole.size)
        assertEquals(4800, split.size)
        assertArrayEquals("16→24 phase must survive frame boundaries", whole, split)
        assertTrue(decodePcm(split).any { it < -1000 })
        assertTrue(decodePcm(split).any { it > 1000 })
    }

    @Test fun closePreventsLateAuthorizedToolResultFromContinuingSession() = Rig().use { r ->
        r.toolResponding(); r.host.gate = CompletableDeferred()
        r.socket.receive("toolResponseCompleted")
        assertEquals(1, r.host.calls.size)
        r.session.close()
        r.socket.listener.onClosed(1000, "closed")
        r.host.gate!!.complete(Unit)
        r.socket.receive("audioDelta20ms")
        assertFalse(r.session.isReady)
        assertTrue(r.socket.toolOutputs().isEmpty())
        assertTrue(r.socket.sent("response.create").isEmpty())
        assertTrue(r.output.writes.isEmpty())
    }

    @Test fun rejectedHistoryReceiptCannotBecomeSuccessfulOrHeard() = Rig().use { r ->
        r.responding(); r.socket.receive("audioDelta20ms")
        r.host.rejectCompletedReceipt = true
        r.socket.receive("audioDone")
        r.socket.receive("responseCompleted")
        assertFalse(r.session.isReady)
        assertEquals(0, r.heardCount())
        assertTrue(r.host.facts.any { it.kind == GptRealtimeSession.FactKind.SESSION_FAILED })
    }

    @Test fun realtimeDefaultsArePresentAndBlankEndpointIsRejected() {
        assertTrue(DesktopDefaults.realtimeModel.isNotBlank())
        assertTrue(DesktopDefaults.realtimeVoice.isNotBlank())
        assertTrue(runCatching {
            GptRealtimeSession.Config(SECRET, "gpt-realtime-2.1", "marin", "", emptyList(), " ")
        }.exceptionOrNull() is IllegalArgumentException)
    }

    private class Rig(apiKey: String = SECRET) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val mic = FakeMic()
        val output = FakeOutput()
        val network = FakeNetwork()
        val host = FakeHost()
        val diagnostics = mutableListOf<GptRealtimeSession.Diagnostic>()
        val session = GptRealtimeSession(
            config = GptRealtimeSession.Config(apiKey, "gpt-realtime-2.1", "marin",
                "请用简洁中文回答。需要读取卡片时调用已提供的工具。",
                listOf(GptRealtimeSession.ToolDefinition("lookup_card", "Read a synthetic test card.",
                    mapOf("type" to "object", "properties" to mapOf("card_id" to mapOf("type" to "string")),
                        "required" to listOf("card_id"), "additionalProperties" to false))),
                DesktopDefaults.localApi("realtime")),
            microphone = mic, output = output, playbackClock = output, transport = network, host = host,
            diagnostics = object : GptRealtimeSession.DiagnosticSink {
                override fun record(diagnostic: GptRealtimeSession.Diagnostic) { diagnostics.add(diagnostic) }
            }, scope = scope)
        val socket get() = network.connections.last()
        fun openWithoutEcho() { session.connect(); socket.listener.onOpen(); socket.receive("sessionCreated") }
        fun ready() { openWithoutEcho(); socket.receive("sessionUpdated"); assertTrue(session.isReady) }
        fun startResponse(responseId: String) {
            ready()
            assertTrue(session.beginTurn("turn-1"))
            mic.frame(ShortArray(1600) { 800 })
            session.finishTurn("turn-1")
            socket.receive("inputCommitted")
            val event = wire("responseCreated")
            event.getJSONObject("response").put("id", responseId)
            socket.receive(event)
        }
        fun responding() { startResponse("resp_fixture_01"); socket.receive("outputItemAdded") }
        fun toolResponding() {
            startResponse("resp_tool_01")
            // Isolate commands caused by the tool result from the already-verified input request.
            socket.writes.clear()
        }
        fun heardCount() = host.facts.count { it.kind == GptRealtimeSession.FactKind.PLAYBACK_HEARD }
        override fun close() { session.close(); scope.cancel() }
    }

    private class FakeNetwork : GptRealtimeSession.TransportFactory {
        val requests = mutableListOf<GptRealtimeSession.ConnectRequest>()
        val connections = mutableListOf<FakeConnection>()
        override fun open(request: GptRealtimeSession.ConnectRequest, listener: GptRealtimeSession.Listener): GptRealtimeSession.Connection {
            requests.add(request)
            return FakeConnection(listener).also { connections.add(it) }
        }
    }

    private class FakeConnection(val listener: GptRealtimeSession.Listener) : GptRealtimeSession.Connection {
        val writes = mutableListOf<String>()
        var closeRequests = 0
        override fun sendText(text: String) { check(closeRequests == 0) { "write after connection close" }; writes.add(text) }
        override fun close() { closeRequests++ }
        fun receive(name: String) = receive(wire(name))
        fun receive(event: JSONObject) = listener.onText(event.toString())
        fun sent(type: String) = writes.map(::JSONObject).filter { it.optString("type") == type }
        fun toolOutputs() = sent("conversation.item.create").filter {
            it.optJSONObject("item")?.optString("type") == "function_call_output"
        }
        fun inputPcm(): ByteArray = sent("input_audio_buffer.append")
            .map { Base64.getDecoder().decode(it.getString("audio")) }.fold(ByteArray(0)) { a, b -> a + b }
    }

    private class FakeMic : PcmInput {
        var starts = 0
        var running = false
        private var receiver: ((ShortArray) -> Unit)? = null
        override fun access(route: PcmInput.Route) = MicrophoneAccess.AVAILABLE
        override fun isRunning() = running
        override fun resourceReleased() = !running
        override fun start(route: PcmInput.Route, onFrame: (ShortArray) -> Unit, onFailure: (String) -> Unit): Boolean {
            check(!running); starts++; running = true; receiver = onFrame; return true
        }
        fun frame(samples: ShortArray) { check(running); receiver!!(samples) }
        override fun requestStop() { running = false }
        override fun stop() { running = false }
        override fun cancel() { running = false }
    }

    private class FakeOutput : SpeechOutput, RealtimePlaybackClock {
        var starts = 0
        var stops = 0
        var finishes = 0
        var played: Long? = 0L
        private var token = 0L
        private var began: (() -> Unit)? = null
        private var done: (() -> Unit)? = null
        val writes = mutableListOf<ByteArray>()
        override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
            starts++; token++; played = 0L; began = onStart; done = onDone; return token
        }
        override suspend fun send(pcm: ByteArray, token: Long): Boolean {
            if (token != this.token) return false
            writes.add(pcm.copyOf())
            val callback = began; began = null; callback?.invoke()
            return true
        }
        override fun finish(token: Long) { if (token == this.token) finishes++ }
        override fun stop() { stops++; token++; began = null; done = null }
        override fun playedFrames(token: Long): Long? = if (token == this.token) played else null
        fun drain() { done?.invoke() }
    }

    /** Fake of the existing host authorization boundary, not a substitute tool runner. */
    private class FakeHost : GptRealtimeSession.Host {
        val calls = mutableListOf<GptRealtimeSession.ToolCall>()
        val facts = mutableListOf<GptRealtimeSession.TurnFact>()
        var gate: CompletableDeferred<Unit>? = null
        var revoked = false
        var authorizationChecks = 0
        var effects = 0
        var rejectCompletedReceipt = false
        override suspend fun executeAuthorized(call: GptRealtimeSession.ToolCall): GptRealtimeSession.ToolResult {
            calls.add(call); gate?.await(); authorizationChecks++
            if (revoked) return GptRealtimeSession.ToolResult(GptRealtimeSession.ToolStatus.DENIED,
                mapOf("error" to "permission_denied"))
            effects++
            return GptRealtimeSession.ToolResult(GptRealtimeSession.ToolStatus.SUCCESS,
                mapOf("found" to true, "title" to "合成测试卡片"))
        }
        override suspend fun onTurnFact(fact: GptRealtimeSession.TurnFact): Boolean {
            facts.add(fact)
            return !(rejectCompletedReceipt && fact.kind == GptRealtimeSession.FactKind.RESPONSE_COMPLETED)
        }
    }

    companion object {
        private const val SECRET = "sk-fixture-only-never-a-real-credential"
        private val fixtures: JSONObject by lazy {
            val relative = "plugin/standard/voice/test/realtime/wire-fixtures.json"
            val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
                .firstOrNull { File(it, relative).isFile } ?: error("Cannot locate " + relative)
            JSONObject(File(root, relative).readText()).getJSONObject("events")
        }
        private fun wire(name: String) = JSONObject(fixtures.getJSONObject(name).toString())
        private fun decodePcm(bytes: ByteArray) = ShortArray(bytes.size / 2) {
            ((bytes[it * 2].toInt() and 255) or (bytes[it * 2 + 1].toInt() shl 8)).toShort()
        }
    }
}
