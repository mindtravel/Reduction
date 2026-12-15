package com.mindtravel.reduction.app.desktophost.capture

import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureRecording
import com.mindtravel.reduction.plugin.device.desktopcapture.DesktopRealtimeCapture
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureFrameInput
import com.mindtravel.reduction.plugin.device.desktopcapture.RealtimeSpeaker

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults

import com.mindtravel.reduction.plugin.standard.voice.realtime.GptRealtimeSession
import com.mindtravel.reduction.plugin.standard.voice.realtime.OpenAiRealtimeVoice
import com.mindtravel.reduction.runtime.api.audio.RealtimeVoiceCatalog
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.Executors

/** Windows composition. Device ownership and the picker consume the common voice ports. */
internal fun desktopRealtimeVoice(
    recording: ((ByteArray) -> Unit) -> CaptureRecording,
    conversation: () -> Conversation,
    tools: () -> AssistantToolBinding,
    diagnostics: DiagnosticLog,
    releaseFailedCapture: (String,String) -> Unit,
    config: com.mindtravel.reduction.plugin.tool.support.IntegrationConfig,
    status: (String) -> Unit
): DesktopRealtimeCapture {
    val executor = Executors.newSingleThreadExecutor { Thread(it,"realtime-voice").apply { isDaemon=true } }
    val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
    val input = CaptureFrameInput()
    lateinit var controller: DesktopRealtimeCapture
    val output = RealtimeSpeaker(executor) { controller.deviceFailed(); status("实时语音播放失败") }
    val model = DesktopDefaults.realtimeModel
    var authorizedRevision: Long? = null
    var grant: String? = null
    val callbacks = object : GptRealtimeSession.Host {
        override suspend fun onTurnFact(fact: GptRealtimeSession.TurnFact): Boolean {
            val turn = fact.turnId
            return when (fact.kind) {
                GptRealtimeSession.FactKind.INPUT_COMMITTED -> turn != null && conversation().recordRealtimeTurn(turn)
                GptRealtimeSession.FactKind.RESPONSE_COMPLETED -> turn != null && fact.responseId != null &&
                    conversation().recordRealtimeTurn(turn, fact.responseId, fact.text)
                GptRealtimeSession.FactKind.SESSION_FAILED, GptRealtimeSession.FactKind.RESPONSE_FAILED -> {
                    if (fact.kind == GptRealtimeSession.FactKind.SESSION_FAILED) controller.providerFailed()
                    status(fact.message ?: "实时语音会话失败"); true
                }
                else -> true
            }
        }
        override suspend fun executeAuthorized(call: GptRealtimeSession.ToolCall): GptRealtimeSession.ToolResult = withContext(Dispatchers.IO) {
            val binding = tools()
            if (grant != binding.scope("realtime","local") || !conversation().hasRealtimeInput(call.turnId) ||
                call.name !in binding.registry) return@withContext GptRealtimeSession.ToolResult(GptRealtimeSession.ToolStatus.DENIED,emptyMap())
            val trace = diagnostics.span(call.turnId,"voice.realtime",JSONObject().put("turnId",call.turnId))
            ensureActive()
            try {
                val result = binding.registry.executeWithOutcome(call.name, JSONObject(call.arguments).toString(),call.callId,
                    parentDiagnostic=trace, modelRequestId=call.responseId)
                GptRealtimeSession.ToolResult(if (result.status == ToolExecution.Status.SUCCEEDED)
                    GptRealtimeSession.ToolStatus.SUCCESS else GptRealtimeSession.ToolStatus.FAILED, mapOf("text" to result.text))
            } finally { binding.release() }
        }
    }
    val provider = OpenAiRealtimeVoice(OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build(),executor,input,output,output,callbacks,
        object : GptRealtimeSession.DiagnosticSink {
            override fun record(diagnostic: GptRealtimeSession.Diagnostic) {
                if (diagnostic.event in setOf("provider_error","configuration_rejected","transport_failure","missing_credential"))
                    status(diagnostic.message)
            }
        },scope)
    val entry = provider.binding(model,"GPT Realtime") {
        val saved = config.localApi("realtime")
        if (saved.credential.isBlank()) throw CaptureFailure("RealtimeCredentialRequired",422)
        authorizedRevision=saved.revision
        val binding = tools()
        grant = binding.scope("realtime","local")
        val declared = binding.registry.specs().map { spec ->
            val properties = spec.toResponsesJson().getJSONObject("parameters").toMap()
            GptRealtimeSession.ToolDefinition(spec.name,spec.description,properties)
        }
        GptRealtimeSession.Config(saved.credential,model,DesktopDefaults.realtimeVoice,"请用用户的语言简洁回答。",declared,saved.endpoint)
    }
    controller = DesktopRealtimeCapture(executor,RealtimeVoiceCatalog(listOf(entry)),input,recording,releaseFailedCapture)
    config.onRealtimeChanged = {
        executor.execute {
            if(authorizedRevision!=null && authorizedRevision!=config.localApi("realtime").revision){
                authorizedRevision=null
                controller.deviceFailed()
            }
        }
    }
    return controller
}
