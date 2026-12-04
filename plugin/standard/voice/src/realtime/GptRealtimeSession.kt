package com.mindtravel.reduction.plugin.standard.voice.realtime

import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.runtime.api.audio.RealtimePlaybackClock
import com.mindtravel.reduction.runtime.api.audio.RealtimeVoiceSession
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

class GptRealtimeSession(
    private val config: Config,
    private val microphone: PcmInput,
    private val output: SpeechOutput,
    private val playbackClock: RealtimePlaybackClock,
    private val transport: TransportFactory,
    private val host: Host,
    private val diagnostics: DiagnosticSink,
    private val scope: CoroutineScope
) : RealtimeVoiceSession {

    class Config(
        val apiKey: String,
        val model: String,
        val voice: String,
        val instructions: String,
        val tools: List<ToolDefinition>,
        val endpoint: String
    ) {
        init {
            require(endpoint.isNotBlank()) { "Realtime endpoint must not be blank" }
        }

        override fun toString(): String =
            "Config(model=$model, voice=$voice, tools=${tools.size}, apiKey=${if (apiKey.isBlank()) "<empty>" else "<redacted>"})"
    }

    data class ToolDefinition(
        val name: String,
        val description: String,
        val parameters: Map<String, Any?>
    )

    data class ConnectRequest(val url: String, val headers: Map<String, String>)

    interface TransportFactory {
        fun open(request: ConnectRequest, listener: Listener): Connection
    }

    interface Connection {
        fun sendText(text: String)
        fun close()
    }

    interface Listener {
        fun onOpen()
        fun onText(text: String)
        fun onFailure(error: Throwable)
        fun onClosed(code: Int, reason: String)
    }

    interface PlaybackClock : RealtimePlaybackClock

    interface Host {
        suspend fun executeAuthorized(call: ToolCall): ToolResult
        suspend fun onTurnFact(fact: TurnFact): Boolean
    }

    data class ToolCall(
        val callId: String,
        val name: String,
        val arguments: Map<String, Any?>,
        val responseId: String,
        val turnId: String
    )

    enum class ToolStatus { SUCCESS, DENIED, FAILED }

    data class ToolResult(val status: ToolStatus, val output: Map<String, Any?>)

    enum class FactKind {
        INPUT_COMMITTED,
        RESPONSE_COMPLETED,
        RESPONSE_CANCELLED,
        RESPONSE_FAILED,
        PLAYBACK_HEARD,
        TOOL_DENIED,
        SESSION_FAILED
    }

    data class TurnFact(
        val kind: FactKind,
        val turnId: String? = null,
        val responseId: String? = null,
        val itemId: String? = null,
        val callId: String? = null,
        val text: String? = null,
        val message: String? = null
    )

    data class Diagnostic(
        val event: String,
        val message: String,
        val attributes: Map<String, String> = emptyMap()
    )

    interface DiagnosticSink {
        fun record(diagnostic: Diagnostic)
    }

    private enum class Phase {
        OFF, CONNECTING, READY, CAPTURING, COMMITTING, CLEARING, RESPONDING,
        INTERRUPTING, DRAINING, STOPPING, FAILED
    }

    private enum class ClearReason { EMPTY_FINISH, CANCEL }

    private var epoch = 0L
    private var phase = Phase.OFF
    private var userClosed = false
    private var connection: Connection? = null

    private var activeTurnId: String? = null
    private var inputHasAudio = false
    private var pendingCommit = false
    private var pendingClear: ClearReason? = null
    private var responseExpected = false

    private var activeResponseId: String? = null
    private var activeItemId: String? = null
    private var activeContentIndex = 0
    private var responseInterrupted = false
    private var responseCompleted = false
    private var awaitingResponseCancel = false
    private var awaitingTruncate = false
    private var truncateAtMs: Int? = null

    private var playbackToken: Long? = null
    private var playbackHeardRecorded = false
    private var transcript = StringBuilder()

    private val resampler = Pcm16Resampler()
    private val terminalResponses = mutableSetOf<String>()
    private val executedCalls = mutableSetOf<String>()
    private var toolWork: kotlinx.coroutines.Job? = null

    override val isReady: Boolean
        get() = phase == Phase.READY
    override val isFailed: Boolean get() = phase == Phase.FAILED

    override fun connect() {
        if (config.apiKey.isBlank()) {
            diagnostic("missing_credential", "Realtime API key is not configured")
            return
        }
        if (userClosed) return
        if (phase != Phase.OFF && phase != Phase.FAILED) return

        val current = ++epoch
        phase = Phase.CONNECTING
        val request = ConnectRequest(
            url = config.endpoint.replaceFirst("https://","wss://")+"?model="+java.net.URLEncoder.encode(config.model,"UTF-8"),
            headers = mapOf("Authorization" to "Bearer ${config.apiKey}")
        )
        try {
            connection = transport.open(request, EpochListener(current))
            diagnostic("connecting", "Opening Realtime connection")
        } catch (error: Throwable) {
            failSession(current, "transport_open_failed", error.message)
        }
    }

    override fun beginTurn(turnId: String): Boolean {
        if (phase != Phase.READY) return false
        if (activeTurnId != null) return false
        if (connection == null) return false
        if (microphone.access(PcmInput.Route.DEFAULT) != com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess.AVAILABLE) {
            diagnostic("microphone_unavailable", "Microphone is not available")
            return false
        }
        activeTurnId = turnId
        inputHasAudio = false
        pendingCommit = false
        pendingClear = null
        responseExpected = false
        responseInterrupted = false
        responseCompleted = false
        playbackToken = null
        playbackHeardRecorded = false
        activeResponseId = null
        activeItemId = null
        activeContentIndex = 0
        transcript = StringBuilder()
        resampler.reset()
        val started = microphone.start(
            PcmInput.Route.DEFAULT,
            onFrame = { samples -> onMicrophoneFrame(turnId, samples) },
            onFailure = { message -> failSession(epoch, "microphone_failed", message) }
        )
        if (!started) {
            activeTurnId = null
            phase = Phase.READY
            diagnostic("microphone_start_failed", "Microphone did not start")
            return false
        }
        phase = Phase.CAPTURING
        return true
    }

    override fun finishTurn(turnId: String) {
        if (activeTurnId != turnId || phase != Phase.CAPTURING) return
        stopMicrophone()
        if (!inputHasAudio) {
            phase = Phase.CLEARING
            pendingClear = ClearReason.EMPTY_FINISH
            sendEvent(JSONObject().put("type", "input_audio_buffer.clear"))
            return
        }
        val tail = resampler.finish()
        if (tail.isNotEmpty()) sendAudio(tail)
        phase = Phase.COMMITTING
        pendingCommit = true
        sendEvent(JSONObject().put("type", "input_audio_buffer.commit"))
    }

    override fun cancelTurn(turnId: String) {
        if (activeTurnId != turnId) return
        if (phase != Phase.CAPTURING && phase != Phase.COMMITTING) return
        stopMicrophone()
        pendingCommit = false
        phase = Phase.CLEARING
        pendingClear = ClearReason.CANCEL
        sendEvent(JSONObject().put("type", "input_audio_buffer.clear"))
    }

    override fun interrupt() {
        if (phase != Phase.RESPONDING && phase != Phase.DRAINING) return
        val responseId = activeResponseId
        val itemId = activeItemId
        val token = playbackToken
        var endMs: Int? = null
        if (token != null) {
            val played = playbackClock.playedFrames(token)
            if (played == null) {
                diagnostic("playback_clock_unavailable", "Playback position is unavailable")
                failSession(epoch, "playback_clock_unavailable", "Playback position is unavailable")
                return
            }
            endMs = (played * 1000L / SAMPLE_RATE).toInt()
        }
        responseInterrupted = true
        toolWork?.cancel()
        output.stop()
        playbackToken = null
        awaitingResponseCancel = responseId != null && responseId !in terminalResponses
        awaitingTruncate = itemId != null && endMs != null
        truncateAtMs = endMs
        phase = Phase.INTERRUPTING
        if (awaitingResponseCancel) {
            sendEvent(JSONObject().put("type", "response.cancel").put("response_id", responseId))
        }
        if (itemId != null && endMs != null) {
            sendEvent(JSONObject().put("type", "conversation.item.truncate")
                .put("item_id", itemId)
                .put("content_index", activeContentIndex)
                .put("audio_end_ms", endMs))
        }
        completeInterruptIfConfirmed()
    }

    override fun close() {
        userClosed = true
        toolWork?.cancel()
        epoch++
        phase = Phase.STOPPING
        stopMicrophone()
        output.stop()
        playbackToken = null
        val current = connection
        connection = null
        try {
            current?.close()
        } catch (_: Throwable) {
        }
        phase = Phase.OFF
        diagnostic("closed", "Realtime session closed")
    }

    private inner class EpochListener(private val bound: Long) : Listener {
        override fun onOpen() {
            if (!isCurrent(bound)) return
            sendSessionUpdate()
        }

        override fun onText(text: String) {
            if (!isCurrent(bound)) return
            handleText(bound, text)
        }

        override fun onFailure(error: Throwable) {
            if (!isCurrent(bound)) return
            failSession(bound, "transport_failure", error.message)
        }

        override fun onClosed(code: Int, reason: String) {
            if (!isCurrent(bound)) return
            if (phase == Phase.FAILED || phase == Phase.OFF || phase == Phase.STOPPING) return
            failSession(bound, "transport_closed", "connection closed code=$code reason=$reason")
        }
    }

    private fun isCurrent(bound: Long): Boolean = bound == epoch && !userClosed && connection != null

    private fun handleText(bound: Long, text: String) {
        val event = try {
            JSONObject(text)
        } catch (_: Throwable) {
            diagnostic("invalid_event", "Realtime event was not valid JSON")
            return
        }
        when (event.optString("type")) {
            "session.created" -> Unit
            "session.updated" -> handleSessionUpdated(event)
            "input_audio_buffer.committed" -> handleInputCommitted()
            "input_audio_buffer.cleared" -> handleInputCleared()
            "response.created" -> handleResponseCreated(event)
            "response.output_item.added" -> handleOutputItemAdded(event)
            "response.output_audio.delta" -> handleAudioDelta(event)
            "response.output_audio.done" -> handleAudioDone(event)
            "response.output_audio_transcript.delta" -> handleTranscriptDelta(event)
            "response.output_audio_transcript.done" -> handleTranscriptDone(event)
            "response.function_call_arguments.delta" -> Unit
            "response.function_call_arguments.done" -> Unit
            "response.output_item.done" -> Unit
            "response.done" -> handleResponseDone(bound, event)
            "conversation.item.truncated" -> handleItemTruncated(event)
            "error" -> handleError(event)
            else -> Unit
        }
    }

    private fun sendSessionUpdate() {
        val session = JSONObject()
            .put("type", "realtime")
            .put("output_modalities", JSONArray().put("audio"))
            .put("instructions", config.instructions)
            .put("audio", JSONObject()
                .put("input", JSONObject()
                    .put("format", JSONObject().put("type", "audio/pcm").put("rate", SAMPLE_RATE))
                    .put("turn_detection", JSONObject.NULL))
                .put("output", JSONObject()
                    .put("format", JSONObject().put("type", "audio/pcm").put("rate", SAMPLE_RATE))
                    .put("voice", config.voice)))
            .put("tools", JSONArray().apply {
                for (tool in config.tools) {
                    put(JSONObject()
                        .put("type", "function")
                        .put("name", tool.name)
                        .put("description", tool.description)
                        .put("parameters", JSONObject(tool.parameters)))
                }
            })
            .put("tool_choice", "auto")
        sendEvent(JSONObject().put("type", "session.update").put("session", session))
    }

    private fun handleSessionUpdated(event: JSONObject) {
        if (phase != Phase.CONNECTING) return
        val session = event.optJSONObject("session") ?: return
        if (!isDesiredSession(session)) {
            failSession(epoch,"configuration_rejected", "session.updated did not echo the requested configuration")
            return
        }
        phase = Phase.READY
        diagnostic("ready", "Realtime session configured")
    }

    private fun isDesiredSession(session: JSONObject): Boolean {
        if (session.optString("type") != "realtime") return false
        val model = session.optString("model")
        if (model.isNotBlank() && model != config.model &&
            !model.matches(Regex(Regex.escape(config.model) + "-[0-9]{4}-[0-9]{2}-[0-9]{2}"))) return false
        val modalities = session.optJSONArray("output_modalities") ?: return false
        if (modalities.length() != 1 || modalities.optString(0) != "audio") return false
        val audio = session.optJSONObject("audio") ?: return false
        val input = audio.optJSONObject("input") ?: return false
        val output = audio.optJSONObject("output") ?: return false
        val inputFormat = input.optJSONObject("format") ?: return false
        if (inputFormat.optString("type") != "audio/pcm" || inputFormat.optInt("rate") != SAMPLE_RATE) return false
        val outputFormat = output.optJSONObject("format") ?: return false
        if (outputFormat.optString("type") != "audio/pcm" || outputFormat.optInt("rate") != SAMPLE_RATE) return false
        if (!input.isNull("turn_detection")) return false
        if (config.voice.isNotBlank() && output.optString("voice") != config.voice) return false
        return true
    }

    private fun handleInputCommitted() {
        if (!pendingCommit) return
        pendingCommit = false
        val turnId = activeTurnId
        val bound = epoch
        scope.launch {
            if (!isCurrent(bound) || activeTurnId != turnId) return@launch
            val saved = host.onTurnFact(TurnFact(FactKind.INPUT_COMMITTED, turnId = turnId))
            if (isCurrent(bound) && activeTurnId == turnId) {
                if (saved) requestResponse() else failSession(bound, "history_receipt_rejected", "Input history receipt was rejected")
            }
        }
    }

    private fun handleInputCleared() {
        val reason = pendingClear ?: return
        pendingClear = null
        if (phase == Phase.FAILED || phase == Phase.OFF || phase == Phase.STOPPING) return
        resetTurn()
        phase = Phase.READY
        diagnostic(
            "input_cleared",
            if (reason == ClearReason.CANCEL) "Cancelled input cleared" else "Empty input cleared"
        )
    }

    private fun requestResponse() {
        if (connection == null || userClosed) return
        responseExpected = true
        sendEvent(JSONObject()
            .put("type", "response.create")
            .put("response", JSONObject().put("output_modalities", JSONArray().put("audio"))))
    }

    private fun handleResponseCreated(event: JSONObject) {
        if (!responseExpected) return
        val response = event.optJSONObject("response") ?: return
        val id = response.optString("id")
        if (id.isBlank()) return
        responseExpected = false
        activeResponseId = id
        activeItemId = null
        activeContentIndex = 0
        responseInterrupted = false
        responseCompleted = false
        awaitingResponseCancel = false
        awaitingTruncate = false
        playbackToken = null
        playbackHeardRecorded = false
        transcript = StringBuilder()
        phase = Phase.RESPONDING
    }

    private fun handleOutputItemAdded(event: JSONObject) {
        if (!isActiveResponse(event)) return
        val item = event.optJSONObject("item") ?: return
        val id = item.optString("id")
        if (id.isNotBlank()) activeItemId = id
        activeContentIndex = event.optInt("content_index", 0)
    }

    private fun handleAudioDelta(event: JSONObject) {
        if (!isActiveResponse(event) || responseInterrupted) return
        val itemId = event.optString("item_id")
        if (itemId.isNotBlank()) activeItemId = itemId
        activeContentIndex = event.optInt("content_index", activeContentIndex)
        val encoded = event.optString("delta")
        if (encoded.isEmpty()) return
        val pcm = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            diagnostic("invalid_audio_delta", "Audio delta was not valid base64")
            return
        }
        val bound = epoch
        val token = try { ensurePlayback() ?: return } catch (e: Exception) {
            failSession(bound, "playback_failed", e.message)
            return
        }
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            if (!runCatching { output.send(pcm, token) }.getOrDefault(false) && playbackToken == token)
                failSession(bound, "playback_failed", "Playback stopped accepting audio")
        }
    }

    private fun ensurePlayback(): Long? {
        playbackToken?.let { return it }
        val responseId = activeResponseId
        val turnId = activeTurnId
        val token = output.start(
            onStart = { },
            onDone = { onPlaybackDone(responseId, turnId) }
        )
        playbackToken = token
        playbackHeardRecorded = false
        return token
    }

    private fun onPlaybackDone(responseId: String?, turnId: String?) {
        if (playbackHeardRecorded || responseId != activeResponseId || turnId != activeTurnId || responseInterrupted || userClosed) return
        playbackHeardRecorded = true
        val fact = TurnFact(FactKind.PLAYBACK_HEARD, turnId = turnId, responseId = responseId)
        scope.launch {
            host.onTurnFact(fact)
        }
        if (responseCompleted && phase == Phase.DRAINING) {
            resetTurn()
            phase = Phase.READY
        }
    }

    private fun handleAudioDone(event: JSONObject) {
        if (!isActiveResponse(event) || responseInterrupted) return
        val token = playbackToken ?: return
        output.finish(token)
    }

    private fun handleTranscriptDelta(event: JSONObject) {
        if (!isActiveResponse(event) || responseInterrupted) return
        transcript.append(event.optString("delta"))
    }

    private fun handleTranscriptDone(event: JSONObject) {
        if (!isActiveResponse(event) || responseInterrupted) return
        val text = event.optString("transcript")
        if (text.isNotEmpty()) transcript = StringBuilder(text)
    }

    private fun handleResponseDone(bound: Long, event: JSONObject) {
        val response = event.optJSONObject("response") ?: return
        val id = response.optString("id")
        if (id.isBlank() || id != activeResponseId) return
        if (!terminalResponses.add(id)) return
        when (response.optString("status")) {
            "cancelled" -> {
                responseInterrupted = true
                responseCompleted = false
                if (awaitingResponseCancel) awaitingResponseCancel = false
                val turnId = activeTurnId
                scope.launch {
                    host.onTurnFact(TurnFact(FactKind.RESPONSE_CANCELLED, turnId = turnId, responseId = id))
                }
                completeInterruptIfConfirmed()
            }
            "completed" -> {
                if (responseInterrupted) return
                responseCompleted = true
                val turnId = activeTurnId
                val text = responseText(response).ifEmpty { transcript.toString() }
                val tools = try { toolCalls(response, id, turnId.orEmpty()) } catch (error: Exception) {
                    failSession(bound, "invalid_tool_response", error.message)
                    return
                }
                scope.launch {
                    if (!isCurrent(bound) || activeTurnId != turnId || responseInterrupted) return@launch
                    val accepted = host.onTurnFact(TurnFact(
                        FactKind.RESPONSE_COMPLETED,
                        turnId = turnId,
                        responseId = id,
                        itemId = activeItemId,
                        text = text.ifEmpty { null }
                    ))
                    if (!accepted) {
                        failSession(bound, "history_receipt_rejected", "Response history receipt was rejected")
                        return@launch
                    }
                    if (tools.isEmpty()) {
                        if (playbackToken == null || playbackHeardRecorded) {
                            resetTurn()
                            phase = Phase.READY
                        } else {
                            phase = Phase.DRAINING
                        }
                    } else {
                        toolWork = scope.launch { executeTools(bound, tools) }
                    }
                }
            }
            else -> {
                val message = response.optJSONObject("status_details")?.optString("reason").orEmpty()
                responseCompleted = false
                val turnId = activeTurnId
                scope.launch {
                    host.onTurnFact(TurnFact(
                        FactKind.RESPONSE_FAILED,
                        turnId = turnId,
                        responseId = id,
                        message = redact(message.ifEmpty { response.optString("status") })
                    ))
                }
                failSession(bound, "response_failed", message.ifEmpty { response.optString("status") })
            }
        }
    }

    private suspend fun executeTools(bound: Long, calls: List<ToolCall>) {
        for (call in calls) {
            if (!stillActive(bound,call)) return
            if (!executedCalls.add(call.callId)) continue
            val result = try {
                host.executeAuthorized(call)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                diagnostic("tool_execution_failed", error.message.orEmpty())
                failSession(bound, "tool_execution_failed", error.message)
                return
            }
            if (!stillActive(bound,call)) return
            when (result.status) {
                ToolStatus.SUCCESS -> {
                    val item = JSONObject()
                        .put("type", "function_call_output")
                        .put("call_id", call.callId)
                        .put("output", JSONObject(result.output).toString())
                    sendEvent(JSONObject().put("type", "conversation.item.create").put("item", item))
                    requestResponse()
                }
                ToolStatus.DENIED -> {
                    host.onTurnFact(TurnFact(
                        FactKind.TOOL_DENIED,
                        turnId = call.turnId,
                        responseId = call.responseId,
                        callId = call.callId,
                        message = redact(result.output["error"]?.toString().orEmpty())
                    ))
                    failSession(bound, "tool_denied", "Authorized tool execution was denied")
                    return
                }
                ToolStatus.FAILED -> {
                    host.onTurnFact(TurnFact(
                        FactKind.RESPONSE_FAILED,
                        turnId = call.turnId,
                        responseId = call.responseId,
                        callId = call.callId,
                        message = redact(result.output["error"]?.toString().orEmpty())
                    ))
                    failSession(bound, "tool_failed", "Authorized tool execution failed")
                    return
                }
            }
        }
    }

    private fun handleItemTruncated(event: JSONObject) {
        if (!awaitingTruncate || event.optString("item_id") != activeItemId ||
            event.optInt("content_index",-1) != activeContentIndex || event.optInt("audio_end_ms",-1) != truncateAtMs) return
        awaitingTruncate = false
        completeInterruptIfConfirmed()
    }

    private fun handleError(event: JSONObject) {
        val error = event.optJSONObject("error") ?: return
        val message = redact(error.optString("message"))
        failSession(epoch,"provider_error",message)
    }

    private fun completeInterruptIfConfirmed() {
        if (phase != Phase.INTERRUPTING) return
        if (awaitingResponseCancel || awaitingTruncate) return
        resetTurn()
        phase = Phase.READY
        diagnostic("interrupted", "Active response stopped and truncated")
    }

    private fun toolCalls(response: JSONObject, responseId: String, turnId: String): List<ToolCall> {
        val output = response.optJSONArray("output") ?: return emptyList()
        val calls = mutableListOf<ToolCall>()
        val rawCalls = mutableListOf<com.mindtravel.reduction.runtime.api.model.ToolCall>()
        for (index in 0 until output.length()) {
            val item = output.optJSONObject(index) ?: continue
            if (item.optString("type") != "function_call") continue
            val callId = item.optString("call_id")
            val name = item.optString("name")
            require(callId.isNotBlank() && name.isNotBlank() && callId !in executedCalls)
            require(item.optString("status", "completed") == "completed")
            val raw = item.getString("arguments")
            rawCalls += com.mindtravel.reduction.runtime.api.model.ToolCall(callId,name,raw)
            val arguments = toValueMap(JSONObject(raw))
            calls.add(ToolCall(callId, name, arguments, responseId, turnId))
        }
        if (calls.isNotEmpty()) {
            val specs = config.tools.map { tool ->
                com.mindtravel.reduction.runtime.api.model.ToolSpec.fromDeclaration(JSONObject().put("type","function")
                    .put("name",tool.name).put("description",tool.description).put("parameters",JSONObject(tool.parameters)))
            }
            com.mindtravel.reduction.runtime.api.model.validateModelCalls(rawCalls,specs,com.mindtravel.reduction.runtime.api.model.ToolRequirement.AUTO)
        }
        return calls
    }

    private fun toValueMap(json: JSONObject): Map<String, Any?> {
        val result = LinkedHashMap<String, Any?>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            result[key] = jsonValue(json.opt(key))
        }
        return result
    }

    private fun jsonValue(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> toValueMap(value)
        is JSONArray -> (0 until value.length()).map { jsonValue(value.opt(it)) }
        else -> value
    }

    private fun responseText(response: JSONObject): String {
        val output = response.optJSONArray("output") ?: return ""
        val text = StringBuilder()
        for (index in 0 until output.length()) {
            val item = output.optJSONObject(index) ?: continue
            if (item.optString("type") != "message") continue
            val content = item.optJSONArray("content") ?: continue
            for (partIndex in 0 until content.length()) {
                val part = content.optJSONObject(partIndex) ?: continue
                val transcript = part.optString("transcript")
                if (transcript.isNotEmpty()) {
                    if (text.isNotEmpty()) text.append('\n')
                    text.append(transcript)
                } else {
                    val value = part.optString("text")
                    if (value.isNotEmpty()) {
                        if (text.isNotEmpty()) text.append('\n')
                        text.append(value)
                    }
                }
            }
        }
        return text.toString()
    }

    private fun isActiveResponse(event: JSONObject): Boolean {
        val id = event.optString("response_id")
        if (activeResponseId == null) return false
        if (id.isNotEmpty() && id != activeResponseId) return false
        if (id in terminalResponses) return false
        return true
    }

    private fun onMicrophoneFrame(turnId: String, samples: ShortArray) {
        if (phase != Phase.CAPTURING || activeTurnId != turnId) return
        if (samples.isEmpty()) return
        inputHasAudio = true
        sendAudio(resampler.accept(samples))
    }

    private fun sendAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        sendEvent(JSONObject()
            .put("type", "input_audio_buffer.append")
            .put("audio", Base64.getEncoder().encodeToString(pcm)))
    }

    private fun sendEvent(event: JSONObject) {
        if (userClosed) return
        val target = connection ?: return
        try {
            target.sendText(event.toString())
        } catch (error: Throwable) {
            failSession(epoch, "transport_send_failed", error.message)
        }
    }

    private fun stopMicrophone() {
        try {
            microphone.stop()
        } catch (_: Throwable) {
        }
    }

    private fun resetTurn() {
        activeTurnId = null
        inputHasAudio = false
        pendingCommit = false
        pendingClear = null
        responseExpected = false
        activeResponseId = null
        activeItemId = null
        activeContentIndex = 0
        responseInterrupted = false
        responseCompleted = false
        awaitingResponseCancel = false
        awaitingTruncate = false
        playbackToken = null
        transcript = StringBuilder()
        resampler.reset()
    }

    private fun stillActive(bound: Long, call: ToolCall) = isCurrent(bound) && !responseInterrupted &&
        activeTurnId == call.turnId && activeResponseId == call.responseId

    private fun failSession(bound: Long, event: String, message: String?) {
        if (bound != epoch || userClosed) return
        if (phase == Phase.FAILED || phase == Phase.STOPPING || phase == Phase.OFF) return
        epoch++
        phase = Phase.FAILED
        val safeMessage = redact(message.orEmpty())
        diagnostic(event, safeMessage)
        stopMicrophone()
        try {
            output.stop()
        } catch (_: Throwable) {
        }
        playbackToken = null
        responseExpected = false
        pendingCommit = false
        pendingClear = null
        val current = connection
        connection = null
        try {
            current?.close()
        } catch (_: Throwable) {
        }
        val turnId = activeTurnId
        val responseId = activeResponseId
        scope.launch {
            host.onTurnFact(TurnFact(
                FactKind.SESSION_FAILED,
                turnId = turnId,
                responseId = responseId,
                message = safeMessage
            ))
        }
    }

    private fun diagnostic(event: String, message: String) {
        diagnostics.record(Diagnostic(event, redact(message)))
    }

    private fun redact(value: String): String {
        var result = value
        if (config.apiKey.isNotBlank()) result = result.replace(config.apiKey, REDACTED)
        result = BEARER.replace(result, "Bearer $REDACTED")
        result = API_KEY.replace(result, "api_key=$REDACTED")
        return result
    }

    private class Pcm16Resampler {
        private val buffer = ArrayList<Short>()
        private var bufferStart = 0L
        private var totalInput = 0L
        private var nextOutput = 0L

        fun reset() {
            buffer.clear()
            bufferStart = 0L
            totalInput = 0L
            nextOutput = 0L
        }

        fun accept(samples: ShortArray): ByteArray {
            if (samples.isEmpty()) return ByteArray(0)
            for (sample in samples) buffer.add(sample)
            totalInput += samples.size
            return pump(false)
        }

        fun finish(): ByteArray = pump(true)

        private fun pump(flush: Boolean): ByteArray {
            val out = ArrayList<Short>()
            while (true) {
                val numerator = nextOutput * 2
                val index = numerator / 3
                val fraction = (numerator % 3).toInt()
                if (index >= totalInput) break
                if (fraction != 0 && index + 1 >= totalInput && !flush) break
                val at = (index - bufferStart).toInt()
                val first = buffer[at].toInt()
                val second = when {
                    fraction == 0 -> first
                    index + 1 < totalInput -> buffer[(index + 1 - bufferStart).toInt()].toInt()
                    else -> first
                }
                val value = if (fraction == 0) first else (first * (3 - fraction) + second * fraction) / 3
                out.add(value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                nextOutput++
            }
            compact()
            val bytes = ByteArray(out.size * 2)
            for (i in out.indices) {
                val value = out[i].toInt()
                bytes[i * 2] = (value and 0xff).toByte()
                bytes[i * 2 + 1] = ((value shr 8) and 0xff).toByte()
            }
            return bytes
        }

        private fun compact() {
            val keep = (nextOutput * 2 / 3) - bufferStart
            if (keep > 8192) {
                buffer.subList(0, keep.toInt()).clear()
                bufferStart += keep
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 24_000
        const val REDACTED = "[redacted]"
        val BEARER = Regex("(?i)Bearer\\s+\\S+")
        val API_KEY = Regex("(?i)api_key=\\S+")
    }
}
