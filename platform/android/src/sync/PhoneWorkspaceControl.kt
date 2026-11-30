package com.mindtravel.reduction.feature.sync

import com.mindtravel.reduction.model.chat.ChatGateway
import com.mindtravel.reduction.model.chat.PairedApiModel
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.feature.chat.ui.AssistantTurnCapabilities
import com.mindtravel.reduction.model.chat.ToolSpec
import com.mindtravel.reduction.core.ApiException
import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.NetworkException
import com.mindtravel.reduction.diagnostics.DiagnosticContext
import com.mindtravel.reduction.model.chat.DiagnosticModelData
import org.json.JSONArray
import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.hardware.pc.PcGateway
import com.mindtravel.reduction.hardware.pc.PcProfile
import com.mindtravel.reduction.hardware.pc.PcCommandFailed
import com.mindtravel.reduction.hardware.pc.PcTransportException
import com.mindtravel.reduction.feature.pc.ui.ComputerAccess
import com.mindtravel.reduction.personal.BlobHash
import com.mindtravel.reduction.personal.PersonalWire
import com.mindtravel.reduction.personal.SealedPersonalExchange
import com.mindtravel.reduction.model.chat.ModelTransportResponse
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CancellationException

/** A missing reply cannot authorize a new remote execution under another request identity. */
internal class PhoneModelExecutionUncertain(val transportRequestId: String, cause: Throwable) :
    ApiException("电脑端请求结果未确认，已停止自动重试。请在电脑上查看执行状态。", cause)

/** Workspace permissions are a separate desktop grant over the end-to-end sealed connection. */
internal class PhoneWorkspaceControl(
    private val exchange: SealedPersonalExchange,
    private val pcGateway: PcGateway,
    private val configuredProfile: () -> PcProfile,
    questionsFolder:File,
    private val acceptChiefNotification:(JSONObject)->Boolean,
    private val changed:()->Unit,
    private val connectionGeneration: (PcProfile) -> Long = { 0L },
    private val connectionFailed: (PcProfile, Long, Throwable) -> Unit = { _, _, _ -> },
    private val closeTimeoutMs: Long = 3_000,
    private val synchronizeAttachments: (PcProfile, String, String, ChiefDispatchOrigin, CancelSignal) -> Unit = { _, _, _, _, _ ->
        error("当前手机未接入聊天原件同步，请更新后重试")
    }
) {
    private data class ApiCatalog(val profile: PcProfile, val hostKey: String, val peer: String, val roles: String)
    @Volatile private var apiCatalog: ApiCatalog? = null

    fun verifyConnection(profile: PcProfile, cancellation: CancelSignal): ComputerAccess {
        cancellation.ensureActive()
        check(configuredProfile() == profile) { "电脑连接已变化" }
        val key = pcGateway.pairedHostKey(profile) ?: return ComputerAccess.PAIRING_REQUIRED
        val pair = library(profile, key)
        if (pair == null) {
            val endpoint = controlEndpoint(profile, key, null, cancellation)
            val raw = pcGateway.sendToPinnedHost(profile, key, endpoint.health, byteArrayOf(), cancellation)
            val health = JSONObject(raw)
            require(health.optString("protocol") == PersonalWire.PROTOCOL &&
                health.optString("library").isNotBlank()) { "电脑没有返回有效的个人库健康回执" }
            return ComputerAccess.PAIRING_REQUIRED
        }
        val request = JSONObject().put("protocol", "workspace-control-v1").put("operation", "catalog")
            .put("credential", pair.identity).put("turn", "connection-check")
        val reply = send(profile, request, key, cancellation, expectedPeer = pair.identity)
            ?: throw NetworkException("电脑没有返回连接检查回执")
        require(reply.optString("protocol") == "workspace-control-v1") { "电脑连接协议不兼容" }
        if (reply.has("error")) throw ApiException(reply.getString("error"))
        val value = reply.getJSONObject("value")
        if (value.length() == 0) return ComputerAccess.AUTHORIZATION_REQUIRED
        val extensionScope = value.opt("extensionScope")
        val questionScope = value.opt("assistantQuestionScope")
        require(extensionScope is String && extensionScope.isNotBlank() && value.optJSONArray("extensions") != null &&
            questionScope is String && questionScope.isNotBlank()) { "电脑没有返回当前助手权限目录" }
        cancellation.ensureActive()
        apiCatalog = ApiCatalog(profile, key, pair.identity, value.optJSONObject("apiModels")?.toString() ?: "{}")
        return ComputerAccess.READY
    }

    /** Settings read the last sealed catalog locally. Typing never contacts the desktop. */
    fun modelAvailability(): JSONObject? {
        val profile = configuredProfile()
        val hostKey = pcGateway.pairedHostKey(profile) ?: return null
        val peer = library(profile,hostKey)?.identity ?: return null
        val known = apiCatalog?.takeIf { it.profile == profile && it.hostKey == hostKey && it.peer == peer && pcGateway.isConnectedTo(profile) }
        return JSONObject().apply { if (known != null) put("roles",JSONObject(known.roles)) }
    }

    private val questions = PhoneChiefQuestions(questionsFolder)
    @Volatile private var verifiedEndpoint: VerifiedEndpoint? = null

    private data class Endpoint(val port: Int, val windows: Boolean = false) {
        val curl = if (windows) "/mnt/c/Windows/System32/curl.exe" else "curl"
        private val base = "http://127.0.0.1:$port"
        val health = "$curl -s -m 60 --noproxy '*' -H 'X-Reduction: 1' $base/personal/health"
        val control = "$curl -s -m 60 --noproxy '*' -H 'X-Reduction: 1' -H 'Content-Type: application/json' --data-binary @- $base/control/exchange"

    }
    private data class VerifiedEndpoint(val profile: PcProfile, val hostKey: String, val identity: String, val endpoint: Endpoint)
    private fun library(profile: PcProfile, hostKey: String): SealedPersonalExchange.Pairing? {
        require(configuredProfile()==profile && pcGateway.pairedHostKey(profile)==hostKey) { "工作区控制连接已变化" }
        return exchange.controlPairing(BlobHash.of(pcGateway.publicKey().trim().toByteArray(Charsets.UTF_8)).value)
    }
    private fun credential(profile: PcProfile, hostKey: String) = library(profile,hostKey)?.identity

    fun apiGateway(profile: PcProfile, model: PairedApiModel): ChatGateway? {
        if (configuredProfile() != profile) return null
        val key = pcGateway.pairedHostKey(profile) ?: return null
        val peer = library(profile,key)?.identity ?: return null
        var scope: String? = null
        return model.gateway { body, signal, diagnostic, delta ->
            val request = JSONObject(String(body,Charsets.UTF_8)).put("scope",scope)
            modelResponse(profile,request.toString().toByteArray(Charsets.UTF_8),signal,"api",delta,peer,key,diagnostic) { acknowledgment ->
                val issued = acknowledgment.getString("scope")
                check(issued.matches(Regex("[a-f0-9]{64}")) && (scope == null || scope == issued)) { "电脑模型授权已变化" }
                scope = issued
            }
        }
    }

    fun codexResponse(profile: PcProfile, body: ByteArray, cancellation: CancelSignal, diagnostic: DiagnosticContext? = null): ModelTransportResponse =
        ModelTransportResponse.fromJson(JSONObject(modelResponse(profile, body, cancellation, "codex", null, diagnostic = diagnostic)))

    fun dotResponse(profile: PcProfile, body: ByteArray, cancellation: CancelSignal, delta: ((String) -> Unit)? = null, diagnostic: DiagnosticContext? = null) =
        ModelTransportResponse.fromJson(JSONObject(modelResponse(profile, body, cancellation, "dot", delta, diagnostic = diagnostic)))

    private fun modelResponse(profile: PcProfile, body: ByteArray, cancellation: CancelSignal, provider: String, delta: ((String) -> Unit)?, expectedPeer: String? = null, originalHostKey: String? = null,
                              diagnostic: DiagnosticContext? = null,
                              onStarted: ((JSONObject) -> Unit)? = null): String {
        cancellation.ensureActive()
        val hostKey = originalHostKey ?: pcGateway.pairedHostKey(profile) ?: throw ApiException("请先在「电脑连接」配对运行模型的电脑")
        val pair = library(profile, hostKey) ?: throw ApiException("请先完成个人库配对，再在电脑上授权这台手机")
        require(expectedPeer == null || expectedPeer == pair.identity) { "模型请求的配对电脑已变化" }
        val credential = pair.identity
        val request = JSONObject(String(body, Charsets.UTF_8))
        val id = java.util.UUID.randomUUID().toString()
        val peerHash = BlobHash.of(pair.identity.toByteArray(Charsets.UTF_8)).value
        val requestDigest = DiagnosticModelData.requestDigest(request)
        val link = JSONObject().put("type", "paired_transport").put("peerHash", peerHash)
            .put("transportRequestId", id).put("requestDigest", requestDigest).put("remoteObserved", false)
        val trace = diagnostic?.child("model.phone.transport", JSONObject().put("transportRequestId", id)
            .put("authenticatedSource", "pinned-desktop/" + BlobHash.of(hostKey.toByteArray()).value)
            .put("pairingGeneration", peerHash).put("pairingGenerationScope", "sealed_pair_identity_sha256")
            .put("requestDigest", requestDigest).put("peerHash", peerHash))?.withLinks(JSONArray().put(link))
        trace?.registerSecrets(pair.identity)
        trace?.event("phone.transport.request", JSONObject().put("provider", provider).put("transportRequestId", id)
            .put("requestDigest", requestDigest).put("body", DiagnosticModelData.visible(trace, request))
            .put("remoteInternalState", "not_observed"))
        fun packet(op: String) = JSONObject().put("protocol", "workspace-control-v1").put("operation", op).put("credential", credential)
        fun invoke(query: JSONObject, signal: CancelSignal): JSONObject {
            // A lost poll can be replayed with the same stream ID and offset. A fresh sealed envelope authenticates each attempt.
            val attempts = if (query.optString("operation") == "$provider-read") 15 else 3
            repeat(attempts) { attempt ->
                signal.ensureActive()
                check(configuredProfile() == profile && pcGateway.pairedHostKey(profile) == hostKey) { "配对电脑已变化" }
                val reply = try {
                    send(profile, query, hostKey, signal, reconnect = true, expectedPeer = pair.identity)
                } catch (e: ApiException) {
                    signal.ensureActive()
                    val retryable = e is NetworkException || e is PcTransportException ||
                        (e is PcCommandFailed && e.result.exitCode in setOf(5, 6, 7, 18, 28, 52, 55, 56))
                    if (!retryable || attempt == attempts - 1) throw e
                    null
                }
                if (reply != null) {
                    require(reply.optString("protocol") == "workspace-control-v1") { "请更新电脑上的 Reduction 后重试" }
                    if (reply.has("error")) throw ApiException(reply.getString("error"))
                    return reply
                }
                trace?.event("phone.transport.retry", JSONObject().put("transportRequestId", id)
                    .put("operation", query.getString("operation")).put("attempt", attempt + 1)
                    .put("offset", query.optInt("offset", 0)).put("sameExecution", true))
                if (attempt < attempts - 1) pause(minOf(1_000L, 250L * (attempt + 1)), signal)
            }
            throw NetworkException("未收到已配对电脑的模型回执")
        }
        fun operation(op: String) = packet(op).put("id", id)
        var offset = 0
        var resultObserved = false
        var failed: Throwable? = null
        val cancellationId = java.util.UUID.randomUUID().toString()
        val cancellationSubscription = cancellation.onCancel {
            trace?.event("cancellation.requested", JSONObject().put("requestId", cancellationId)
                .put("targetSpanId", trace.spanId).put("boundary", "phone.transport"))
        }
        try {
            val start = invoke(operation("$provider-start").put("request", request).apply {
                if (provider != "api") put("responseFormat", ModelTransportResponse.FORMAT)
            }, cancellation)
            if (provider != "api") require(start.getJSONObject("value").optString("responseFormat") == ModelTransportResponse.FORMAT) {
                "模型传输格式不匹配，请更新配对两端"
            }
            onStarted?.invoke(start.getJSONObject("value"))
            while (true) {
                val frame = invoke(operation("$provider-read").put("offset", offset), cancellation).getJSONObject("value")
                cancellation.ensureActive()
                val fragment = frame.getString("delta")
                if (fragment.isNotEmpty()) {
                    trace?.event("phone.transport.delta", JSONObject().put("offset", offset).put("characters", fragment.length)
                        .put("endOffset", offset + fragment.length))
                    delta?.invoke(fragment)
                    offset += fragment.length
                }
                if (frame.has("error")) {
                    val error = frame.getString("error")
                    if (frame.optBoolean("retryable")) throw NetworkException(error)
                    throw ApiException(error)
                }
                if (frame.has("result")) {
                    resultObserved = true
                    val result = frame.getString("result")
                    trace?.event("phone.transport.response", JSONObject().put("result", if (provider == "api") DiagnosticModelData.packet(trace, result)
                        else DiagnosticModelData.response(trace, ModelTransportResponse.fromJson(JSONObject(result)).body))
                        .put("receivedCharacters", offset).put("modelCompletionValidated", false), "returned")
                    return result
                }
                if (fragment.isNotEmpty()) pause(90, cancellation)
            }
        } catch (error: Throwable) {
            // invoke has already retried this execution with the same ID. A generic network
            // error would let the outer model loop start it again with a new ID.
            val failure = if (error is NetworkException && !resultObserved && !cancellation.isCancelled)
                PhoneModelExecutionUncertain(id, error) else error
            failed = failure
            val details = JSONObject().put("receivedCharacters", offset).put("cancelled", cancellation.isCancelled)
            if (failure is PhoneModelExecutionUncertain) {
                details.put("executionOutcome", "unknown").put("transportRequestId", failure.transportRequestId)
                    .put("automaticReexecutionAllowed", false)
            }
            trace?.failure("phone.transport.failure", failure, details)
            throw failure
        } finally {
            cancellationSubscription.close()
            var closeAcknowledged = false
            if (configuredProfile() == profile && pcGateway.isConnectedTo(profile) && pcGateway.pairedHostKey(profile) == hostKey) {
                val cleanup = CancelSignal()
                val deadline = cleanupDeadlines.schedule({ cleanup.cancel() }, closeTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                try {
                    runCatching { send(profile, operation("$provider-close"), hostKey, cleanup, expectedPeer = pair.identity) }
                        .onSuccess { closeAcknowledged = it != null && !it.has("error") }
                } finally { deadline.cancel(false) }
            }
            trace?.event("phone.transport.closed", JSONObject().put("resultObserved", resultObserved)
                .put("closeAcknowledged", closeAcknowledged).put("remoteStoppedObserved", false)
                .put("receivedCharacters", offset).put("localExecutionEnded", true),
                if (cancellation.isCancelled || failed is CancellationException) "cancelled" else if (failed != null) "failed" else "returned")
        }
    }

    internal fun rememberChiefQuestion(profile:PcProfile,project:String,scope:String,turn:String,prompt:String,subjectContext:String){
        val key = requireNotNull(pcGateway.pairedHostKey(profile))
        questions.save(requireNotNull(credential(profile,key)),project,scope,turn,prompt,subjectContext)
        changed()
    }

    private fun receiveChiefNotifications(profile: PcProfile) {
        val deliver = acceptChiefNotification
        val hostKey = pcGateway.pairedHostKey(profile) ?: return
        val pair = library(profile,hostKey) ?: return
        val credential = pair.identity
        fun request(operation: String) = JSONObject().put("protocol", "workspace-control-v1")
            .put("operation", operation).put("credential", credential)
        val reply = send(profile, request("notifications"), hostKey, expectedPeer=pair.identity) ?: return
        if (reply.optString("protocol") != "workspace-control-v1") return
        apiCatalog = ApiCatalog(profile,hostKey,pair.identity,reply.optJSONObject("apiModels")?.toString() ?: "{}")
        val events = reply.optJSONArray("value") ?: return
        for (index in 0 until events.length()) {
            if (configuredProfile() != profile || pcGateway.pairedHostKey(profile) != hostKey) return
            val event = events.getJSONObject(index)
            if (!deliver(event)) return
            val ack = send(profile, request("ack-notification").put("id", event.getString("id")), hostKey)
            if (ack?.optBoolean("value") != true) return
        }
        if (events.length() > 0) changed()
    }

    internal fun assistantCapabilities(profile: PcProfile, turn: String, userText: String, origin: ChiefDispatchOrigin?,
                                       cancellation: CancelSignal = CancelSignal(),
                                       localTools: () -> List<ChatTool>): AssistantTurnCapabilities {
        cancellation.ensureActive()
        fun local() = AssistantTurnCapabilities(extensions = localTools())
        fun connected() = configuredProfile() == profile && pcGateway.isConnectedTo(profile)
        if (profile.host.isBlank() || profile.user.isBlank() || !connected()) return local()
        val hostKey = pcGateway.pairedHostKey(profile) ?: return local()
        val pair = library(profile,hostKey) ?: return local()
        val credential = pair.identity
        fun request(operation: String) = JSONObject().put("protocol", "workspace-control-v1")
            .put("operation", operation).put("turn", turn).put("credential", credential)
        val catalog = send(profile, request("catalog"), hostKey, cancellation, expectedPeer=pair.identity)
        if (catalog?.optString("protocol") != "workspace-control-v1") return local()
        apiCatalog = ApiCatalog(profile,hostKey,pair.identity,catalog.optJSONObject("value")?.optJSONObject("apiModels")?.toString() ?: "{}")
        val capability = catalog.optJSONObject("value")?.takeIf { it.has("extensionScope") } ?: return local()
        val declarations = capability.getJSONArray("extensions")
        val extensionScope = capability.getString("extensionScope")
        val extensions = (0 until declarations.length()).map { index ->
            object : ChatTool {
                override val spec = ToolSpec.fromDeclaration(declarations.getJSONObject(index))
                override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
                override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                    val query = request("extension-call").put("scope",extensionScope).put("tool",spec.name)
                        .put("arguments",JSONObject(argumentsJson))
                    val response = requireNotNull(send(profile,query,hostKey,cancellation,expectedPeer=pair.identity)) { "未收到电脑工具回执" }
                    if (response.has("error")) error(response.getString("error"))
                    val value = response.getJSONObject("value")
                    return ToolExecution(value.getString("text"), status = ToolExecution.Status.valueOf(value.getString("status")),
                        errorCode = value.opt("errorCode") as? String)
                }
            }
        }
        val scopeForQuestion = capability.getString("assistantQuestionScope")
        val recordQuestion = { prompt: String, words: String ->
            questions.save(credential, "", scopeForQuestion, turn, prompt, words)
            changed()
        }
        val descriptor = capability.optJSONObject("tool") ?: return AssistantTurnCapabilities(null,extensions,recordQuestion)
        val scope = capability.getString("scope")
        require(scope.isNotBlank() && connected()) { "电脑连接已变化，请重新连接" }
        val notify = capability.optBoolean("notifications")
        fun verifyScope() {
            cancellation.ensureActive()
            check(connected() && library(profile, hostKey)?.identity == pair.identity) { "工作区配对已变化，请重新发送这条消息" }
            val latest = send(profile, request("catalog"), hostKey, cancellation, expectedPeer=pair.identity)
            check(latest?.optJSONObject("value")?.optString("scope") == scope) {
                "工作区绑定或委派权限已变化，请重新发送这条消息"
            }
        }
        val delegate = PhoneAssistantTool(descriptor, verifyScope = ::verifyScope) { arguments ->
            check(connected()) { "电脑已断开，请重新连接后继续" }
            if (arguments.has("goal") && origin?.attachments?.isNotEmpty() == true) {
                synchronizeAttachments(profile, hostKey, pair.identity, origin, cancellation)
                verifyScope()
            }
            val call = request("call").put("scope", scope).put("text", userText).put("arguments", arguments)
            if (origin != null && arguments.has("goal")) {
                call.put("originMessageId", origin.messageId).put("originAt", origin.at)
                if (origin.attachments.isNotEmpty()) call.put("attachments", origin.attachmentsJson())
                if (notify) call.put("notify", true)
            }
            cancellation.ensureActive()
            val response = send(profile, call, hostKey, cancellation, expectedPeer=pair.identity)
            check(response?.optString("protocol") == "workspace-control-v1") { "电脑没有返回交办结果" }
            check(connected()) { "电脑连接已变化，请在原工作区查看进度" }
            if (response!!.has("error")) error(response.getString("error"))
            val text = response.getString("value")
            if (call.optBoolean("notify") && response.opt("awaitingNotification") == true) {
                val receipt = JSONObject(text)
                val project = receipt.getString("project")
                val projects = descriptor.getJSONObject("parameters").getJSONObject("properties")
                    .getJSONObject("project").getJSONArray("enum")
                val requested = arguments.optString("project").ifBlank {
                    if (projects.length() == 1) projects.getString(0) else ""
                }
                require(project.isNotBlank() && project == requested &&
                    (0 until projects.length()).any { projects.getString(it) == project }) { "电脑返回了其他工作区的交付订阅" }
                changed()
                ToolExecution(text, awaitingNotification = true, notificationProject = project)
            } else ToolExecution(text)
        }
        return AssistantTurnCapabilities(delegate, extensions, recordQuestion)
    }

    internal fun chiefBriefing(profile:PcProfile,project:String,question:String):JSONObject {
        require(configuredProfile()==profile && pcGateway.isConnectedTo(profile)) { "请先连接已配对的电脑" }
        val result=taskView(profile,"chief-briefing",JSONObject().put("project",project).put("question",question)) as JSONObject
        require(configuredProfile()==profile && pcGateway.isConnectedTo(profile)) { "配对连接已变化，请重新选择主管" }
        return result
    }

    fun readTasks(operation:String, args:JSONObject):Any {
        val profile = configuredProfile()
        require(pcGateway.isConnectedTo(profile)) { "请先连接电脑" }
        require(operation in setOf("directory","topics","tasks","order","order-review-material","frozen-card-page","task-original","report-page","detail","record","questions","answer","chief-briefing"))
        return taskView(profile,operation,args)
    }


    fun drain(profile: PcProfile) {
        val hostKey=pcGateway.pairedHostKey(profile) ?: return
        val credential = credential(profile,hostKey) ?: return
        receiveChiefNotifications(profile)
        questions.deliver(credential, { project -> taskView(profile,"chief-question-scope",JSONObject().put("project",project)) as String },
            { question -> taskView(profile,"register-question",question) as JSONObject })
    }

    private fun taskView(profile: PcProfile, operation: String, args: JSONObject): Any {
        val hostKey = requireNotNull(pcGateway.pairedHostKey(profile)) { "请先核对电脑连接" }
        val credential = credential(profile,hostKey) ?: error("请先在电脑授权手机工作区控制")
        val query = JSONObject().put("protocol","workspace-control-v1").put("operation","task")
            .put("credential",credential).put("action",operation).put("args",args)
        val response = send(profile,query,hostKey) ?: error("未收到工作区控制回执")
        if(response.has("error")) error(response.getString("error"))
        return response.get("value")
    }

    private fun send(profile:PcProfile, payload:JSONObject, hostKey:String, cancellation:com.mindtravel.reduction.core.CancelSignal?=null,
                     reconnect:Boolean=false, expectedPeer:String?=null):JSONObject? {
        val generation = connectionGeneration(profile)
        if (generation < 0) throw ApiException("电脑连接已停止，请重新连接")
        return try {
            sendPacket(profile, payload, hostKey, cancellation, reconnect, expectedPeer)
        } catch (error: Exception) {
            verifiedEndpoint = null
            val failure = when (error) {
                is org.json.JSONException -> ApiException("电脑返回了无效的控制回执", error)
                is java.io.IOException -> NetworkException("电脑连接传输中断", error)
                else -> error
            }
            connectionFailed(profile, generation, failure)
            throw failure
        }
    }

    private fun sendPacket(profile:PcProfile, payload:JSONObject, hostKey:String, cancellation:CancelSignal?,
                           reconnect:Boolean, expectedPeer:String?):JSONObject? {
        require(configuredProfile()==profile && (reconnect || pcGateway.isConnectedTo(profile))) { "电脑连接已变化" }
        val pair=library(profile,hostKey) ?: error("请先完成个人库直连配对")
        require(expectedPeer == null || pair.identity == expectedPeer) { "个人库配对已变化" }
        val request=exchange.controlRequest(pair,payload)
        val endpoint = controlEndpoint(profile, hostKey, pair, cancellation)
        val raw = try {
            pcGateway.sendToPinnedHost(profile,hostKey,endpoint.control,request.packet.toString().toByteArray(Charsets.UTF_8),cancellation)
        } catch (failure: Exception) {
            verifiedEndpoint = null
            throw failure
        }
        require(configuredProfile()==profile && pcGateway.isConnectedTo(profile) && pcGateway.pairedHostKey(profile)==hostKey) { "控制回执的连接已变化" }
        require(library(profile,hostKey)?.identity == pair.identity) { "控制回执的个人库配对已变化" }
        if(raw.isBlank()) { verifiedEndpoint = null; throw NetworkException("电脑没有返回控制回执") }
        return try { exchange.controlReply(request,JSONObject(raw)) } catch (failure: Exception) {
            verifiedEndpoint = null
            throw failure
        }
    }

    private fun controlEndpoint(profile: PcProfile, hostKey: String, pair: SealedPersonalExchange.Pairing?,
                                cancellation: CancelSignal?): Endpoint {
        if (profile.syncOnly) return DIRECT // The restricted relay matches this exact command.
        verifiedEndpoint?.takeIf { it.profile == profile && it.hostKey == hostKey && it.identity == pair?.identity }?.let { return it.endpoint }
        fun probe(command: String): String? {
            cancellation?.ensureActive()
            check(configuredProfile() == profile && pcGateway.pairedHostKey(profile) == hostKey) { "电脑配对已变化" }
            return try { pcGateway.sendToPinnedHost(profile, hostKey, command, byteArrayOf(), cancellation).trim() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { cancellation?.ensureActive(); null }
        }
        fun matches(endpoint: Endpoint): Boolean {
            val raw = probe(endpoint.health) ?: return false
            val reply = try { JSONObject(raw) } catch (_: org.json.JSONException) { return false }
            return reply.keys().asSequence().toSet() == setOf("protocol", "library") &&
                reply.opt("protocol") == PersonalWire.PROTOCOL && reply.optString("library").isNotBlank() &&
                (pair == null || reply.opt("library") == pair.library.value)
        }
        val selected = if (matches(DIRECT)) DIRECT else {
            val port = probe(WINDOWS_BACKEND_PORT)?.toIntOrNull()?.takeIf { it in 1..65535 }
            port?.let { Endpoint(it, windows = true) }?.takeIf(::matches)
                ?: throw ApiException("SSH 主机没有返回已配对的个人库，请重新连接到正确的桌面")
        }
        if (pair != null) verifiedEndpoint = VerifiedEndpoint(profile, hostKey, pair.identity, selected)
        return selected
    }

    private fun pause(milliseconds: Long, cancellation: CancelSignal) {
        val wake = java.util.concurrent.CountDownLatch(1)
        cancellation.onCancel { wake.countDown() }.use {
            wake.await(milliseconds, java.util.concurrent.TimeUnit.MILLISECONDS)
            cancellation.ensureActive()
        }
    }

    companion object {
        private val cleanupDeadlines = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "phone-control-cleanup").apply { isDaemon = true }
        }
        const val COMMAND="curl -s -m 60 --noproxy '*' -H 'X-Reduction: 1' -H 'Content-Type: application/json' --data-binary @- http://127.0.0.1:8780/control/exchange"
        private val DIRECT = Endpoint(8780)
        private const val WINDOWS_BACKEND_PORT =
            "/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe -NoProfile -NonInteractive -Command '" +
            "\$ErrorActionPreference=\"Stop\"; \$cfg=Get-Content -Raw -LiteralPath (Join-Path \$env:LOCALAPPDATA \"Reduction/installation.json\") | ConvertFrom-Json; " +
            "if (\$null -eq \$cfg.BackendPort) { 8780 } elseif (\$cfg.BackendPort -is [int] -or \$cfg.BackendPort -is [long]) { \$cfg.BackendPort }'"
    }
}
