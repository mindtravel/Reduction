package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.PairedApiModel
import com.mindtravel.reduction.runtime.model.TaskModelRoles
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.http.DiagnosticModelData
import org.json.JSONArray
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import com.mindtravel.reduction.runtime.api.workflow.PhoneTaskOperations
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcCommandFailed
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import com.mindtravel.reduction.platform.android.pc.ui.ComputerAccess
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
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
    private val acceptWorkspaceNotification:(JSONObject)->Boolean,
    private val changed:()->Unit,
    private val connectionGeneration: (PcProfile) -> Long = { 0L },
    private val connectionFailed: (PcProfile, Long, Throwable) -> Unit = { _, _, _ -> },
    private val closeTimeoutMs: Long = 3_000,
    /** Time a model start, read or close keeps retrying the same request ID through a relay outage. */
    private val retryBudgetMs: Long = PhoneRetryBackoff.BUDGET_MS,
    private val retryFirstDelayMs: Long = PhoneRetryBackoff.FIRST_DELAY_MS,
    private val notificationReceipt: (JSONObject) -> JSONObject? = { null },
    private val taskModelsChanged: () -> Unit = {},
    /** Re-read the full original before/after the existing sync queue; return the actually committed source identity. */
    private val synchronizeOriginal: (PcProfile, String, String, DispatchOrigin, CancelSignal) -> DispatchOrigin = { _, _, _, _, _ ->
        error("当前手机未接入原始消息同步，请更新后重试")
    }
) {
    private data class ModelCatalog(val profile: PcProfile, val hostKey: String, val peer: String,
                                    val generation: Long, val roles: String, val taskRoles: String?)
    @Volatile private var modelCatalog: ModelCatalog? = null

    private fun rememberModels(profile: PcProfile, key: String, peer: String, generation: Long, value: JSONObject?) {
        if (generation < 0 || generation != connectionGeneration(profile)) return
        val next = value?.let { ModelCatalog(profile,key,peer,generation,it.optJSONObject("apiModels")?.toString() ?: "{}",
            TaskModelRoles.parse(it.optJSONObject("taskRoles"))?.toString()) }
        val previous = modelCatalog
        modelCatalog = next
        if (previous != next && (previous?.taskRoles != null || next?.taskRoles != null)) taskModelsChanged()
    }

    fun verifyConnection(profile: PcProfile, cancellation: CancelSignal): ComputerAccess {
        cancellation.ensureActive()
        check(configuredProfile() == profile) { "电脑连接已变化" }
        val key = pcGateway.pairedHostKey(profile) ?: return ComputerAccess.PAIRING_REQUIRED
        val pair = library(profile, key)
        if (pair == null) {
            val endpoint = endpoints.select(profile, key, cancellation).endpoint
            val raw = pcGateway.sendToPinnedHost(profile, key, endpoint.command(PhoneBackendRoute.HEALTH), byteArrayOf(), cancellation)
            val health = JSONObject(raw)
            require(health.optString("protocol") == PersonalWire.PROTOCOL &&
                health.optString("library").isNotBlank()) { "电脑没有返回有效的个人库健康回执" }
            return ComputerAccess.PAIRING_REQUIRED
        }
        val request = JSONObject().put("protocol", "workspace-control-v1").put("operation", "catalog")
            .put("credential", pair.identity).put("turn", "connection-check").put("workspaceProtocol", WorkspaceAssistantProtocol.PROTOCOL)
        val generation = connectionGeneration(profile)
        val reply = send(profile, request, key, cancellation, expectedPeer = pair.identity)
            ?: throw NetworkException("电脑没有返回连接检查回执")
        require(reply.optString("protocol") == "workspace-control-v1") { "电脑连接协议不兼容" }
        if (reply.has("error")) throw ApiException(reply.getString("error"))
        val value = reply.getJSONObject("value")
        if (value.length() == 0) {
            rememberModels(profile,key,pair.identity,generation,null)
            return ComputerAccess.AUTHORIZATION_REQUIRED
        }
        require(value.opt("workspaceProtocol") == WorkspaceAssistantProtocol.PROTOCOL && value.optJSONArray("workspaceTools") != null &&
            (value.opt("authorizationScope") as? String)?.isNotBlank() == true) { "工作区协议不兼容，请更新配对两端" }
        val extensionScope = value.opt("extensionScope")
        val questionScope = value.opt("assistantQuestionScope")
        require(extensionScope is String && extensionScope.isNotBlank() && value.optJSONArray("extensions") != null &&
            questionScope is String && questionScope.isNotBlank()) { "电脑没有返回当前助手权限目录" }
        cancellation.ensureActive()
        rememberModels(profile,key,pair.identity,generation,value)
        return ComputerAccess.READY
    }

    /** Settings read the last sealed catalog locally. Typing never contacts the desktop. */
    fun modelAvailability(): JSONObject? {
        val profile = configuredProfile()
        val hostKey = pcGateway.pairedHostKey(profile) ?: return null
        val peer = library(profile,hostKey)?.identity ?: return null
        val known = modelCatalog?.takeIf { it.profile == profile && it.hostKey == hostKey && it.peer == peer &&
            it.generation == connectionGeneration(profile) && pcGateway.isConnectedTo(profile) }
        return JSONObject().apply {
            if (known != null) {
                put("roles",JSONObject(known.roles))
                known.taskRoles?.let { TaskModelRoles.parse(JSONObject(it))?.let { roles -> put("taskRoles",roles) } }
            }
        }
    }

    private val questions = PhoneWorkspaceQuestions(questionsFolder)
    val endpoints = PhoneBackendSelection(pcGateway) { profile, key ->
        val pair = library(profile, key)
        PhoneBackendSelection.Binding(connectionGeneration(profile), pair?.library?.value, pair?.identity, localLibraryId())
    }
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

    private fun modelResponse(profile: PcProfile, body: ByteArray, cancellation: CancelSignal, provider: String, delta: ((String) -> Unit)?, expectedPeer: String? = null, originalHostKey: String? = null,
                              diagnostic: DiagnosticSpan? = null,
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
        fun invoke(query: JSONObject, signal: CancelSignal, budgetMs: Long = retryBudgetMs, reconnect: Boolean = true): JSONObject {
            // The desktop keys each run by this ID, so a replayed start, read (same offset) or close is the same execution.
            // A fresh sealed envelope authenticates each attempt. The connection is reported lost only when the budget is spent.
            val generation = connectionGeneration(profile)
            val backoff = PhoneRetryBackoff(budgetMs, retryFirstDelayMs)
            var attempt = 0
            while (true) {
                signal.ensureActive()
                check(configuredProfile() == profile && pcGateway.pairedHostKey(profile) == hostKey) { "配对电脑已变化" }
                var transportFailure: ApiException? = null
                val reply = try {
                    send(profile, query, hostKey, signal, reconnect = reconnect, expectedPeer = pair.identity, deferRetryable = true)
                } catch (e: ApiException) {
                    signal.ensureActive()
                    if (!retryableTransport(e)) throw e
                    transportFailure = e
                    null
                }
                if (reply != null) {
                    require(reply.optString("protocol") == "workspace-control-v1") { "请更新电脑上的 Reduction 后重试" }
                    if (reply.has("error")) throw ApiException(reply.getString("error"))
                    return reply
                }
                val failure = transportFailure ?: NetworkException("未收到已配对电脑的模型回执")
                val delay = backoff.next()
                if (delay == null) {
                    if (transportFailure != null) connectionFailed(profile, generation, failure)
                    throw failure
                }
                attempt++
                trace?.event("phone.transport.retry", JSONObject().put("transportRequestId", id)
                    .put("operation", query.getString("operation")).put("attempt", attempt)
                    .put("offset", query.optInt("offset", 0)).put("sameExecution", true))
                pause(delay, signal)
            }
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
                // After the transport already spent its budget, one close attempt is enough: the desktop expires idle runs.
                val closeBudget = if (failed is PhoneModelExecutionUncertain || failed?.let { retryableTransport(it) } == true) 0L else retryBudgetMs
                val cleanup = CancelSignal()
                val deadline = cleanupDeadlines.schedule({ cleanup.cancel() }, closeTimeoutMs + closeBudget, java.util.concurrent.TimeUnit.MILLISECONDS)
                try {
                    runCatching { invoke(operation("$provider-close"), cleanup, closeBudget, reconnect = false) }
                        .onSuccess { closeAcknowledged = true }
                } finally { deadline.cancel(false) }
            }
            trace?.event("phone.transport.closed", JSONObject().put("resultObserved", resultObserved)
                .put("closeAcknowledged", closeAcknowledged).put("remoteStoppedObserved", false)
                .put("receivedCharacters", offset).put("localExecutionEnded", true),
                if (cancellation.isCancelled || failed is CancellationException) "cancelled" else if (failed != null) "failed" else "returned")
        }
    }

    internal fun rememberWorkspaceQuestion(profile:PcProfile,project:String,scope:String,turn:String,prompt:String,subjectContext:String){
        val key = requireNotNull(pcGateway.pairedHostKey(profile))
        questions.save(requireNotNull(credential(profile,key)),project,scope,turn,prompt,subjectContext)
        changed()
    }

    private fun receiveWorkspaceNotifications(profile: PcProfile) {
        val deliver = acceptWorkspaceNotification
        val hostKey = pcGateway.pairedHostKey(profile) ?: return
        val pair = library(profile,hostKey) ?: return
        val credential = pair.identity
        fun request(operation: String) = JSONObject().put("protocol", "workspace-control-v1")
            .put("operation", operation).put("credential", credential)
        val generation = connectionGeneration(profile)
        val reply = send(profile, request("notifications"), hostKey, expectedPeer=pair.identity) ?: return
        if (reply.optString("protocol") != "workspace-control-v1") return
        rememberModels(profile,hostKey,pair.identity,generation,reply.takeUnless { it.has("error") })
        val events = reply.optJSONArray("value") ?: return
        for (index in 0 until events.length()) {
            if (configuredProfile() != profile || pcGateway.pairedHostKey(profile) != hostKey || library(profile, hostKey)?.identity != pair.identity) return
            val event = events.getJSONObject(index)
            val native = event.opt("protocol") == ConversationDeliveryProtocol.PROTOCOL
            if (native) require(event.opt("libraryId") == pair.library.value && event.opt("libraryId") == localLibraryId() &&
                event.opt("conversationId") == ASSISTANT_MAIN_CONVERSATION) { "通知不属于当前个人库或会话" }
            if (!deliver(event)) return
            val receipt = notificationReceipt(event)
            if (native && receipt == null) return // Acceptance alone proves neither a persisted history line nor a committed clear cutoff.
            val query = request("ack-notification").put("id", event.getString("id"))
            if (receipt != null) query.put("receipt", checkedReceipt(receipt))
            if (configuredProfile() != profile || pcGateway.pairedHostKey(profile) != hostKey || library(profile, hostKey)?.identity != pair.identity) return
            if (native) require(event.getString("libraryId") == localLibraryId()) { "通知保存后的个人库已变化" }
            val ack = send(profile, query, hostKey, expectedPeer = pair.identity)
            if (ack?.optBoolean("value") != true) return
        }
        if (events.length() > 0) changed()
    }

    internal fun assistantCapabilities(profile: PcProfile, turn: String, userText: String, origin: DispatchOrigin?,
                                       cancellation: CancelSignal = CancelSignal(),
                                       localTools: () -> List<ChatTool>): AssistantTurnCapabilities {
        cancellation.ensureActive()
        fun local() = AssistantTurnCapabilities(extensions = localTools(), workspaceTools = emptyList(), completeWorkspaceReply = { it })
        val generation = connectionGeneration(profile)
        fun connected() = generation >= 0 && connectionGeneration(profile) == generation && configuredProfile() == profile && pcGateway.isConnectedTo(profile)
        if ((profile != ComputerGateway.PROFILE && (profile.host.isBlank() || profile.user.isBlank())) || !connected()) return local()
        val hostKey = pcGateway.pairedHostKey(profile) ?: return local()
        val pair = library(profile,hostKey) ?: return local()
        val credential = pair.identity
        fun request(operation: String) = JSONObject().put("protocol", "workspace-control-v1")
            .put("operation", operation).put("turn", turn).put("credential", credential)
        fun checkPeer() {
            cancellation.ensureActive()
            check(connected() && pcGateway.pairedHostKey(profile) == hostKey && library(profile, hostKey)?.identity == pair.identity) { "工作区配对或连接已变化，请重新发送这条消息" }
        }
        fun catalog(reference: DispatchOrigin?): JSONObject {
            checkPeer()
            val query = request("catalog").put("workspaceProtocol", WorkspaceAssistantProtocol.PROTOCOL)
            if (reference != null) query.put("origin", originJson(reference))
            val response = requireNotNull(send(profile, query, hostKey, cancellation, expectedPeer = pair.identity)) { "电脑没有返回助手目录" }
            require(response.opt("protocol") == "workspace-control-v1") { "电脑控制协议不兼容" }
            if (response.has("error")) throw ApiException(response.getString("error"))
            val value = response.optJSONObject("value") ?: error("电脑助手目录格式无效")
            if (value.length() == 0) {
                rememberModels(profile,hostKey,pair.identity,generation,null)
                return value
            }
            require(value.opt("workspaceProtocol") == WorkspaceAssistantProtocol.PROTOCOL && value.optJSONArray("workspaceTools") != null &&
                (value.opt("authorizationScope") as? String)?.isNotBlank() == true && !value.has("tool")) { "电脑返回了旧版工作区目录，请更新配对两端" }
            checkPeer()
            return value
        }
        var captured = origin?.copy(attachments = origin.attachments.toList())
        if (captured != null) checkOrigin(captured, localLibraryId())
        var adoptionAuthorization: String? = null
        if (captured != null && captured.libraryId != pair.library.value) {
            val before = catalog(null)
            if (before.length() == 0) return local()
            adoptionAuthorization = before.getString("authorizationScope")
            val actual = synchronizeOriginal(profile, hostKey, pair.identity, captured, cancellation)
            checkPeer()
            require(sameOriginal(captured, actual) && actual.libraryId == pair.library.value) { "同步后的原消息身份已变化" }
            checkOrigin(actual, localLibraryId())
            captured = actual.copy(attachments = actual.attachments.toList())
        }
        val boundOrigin = captured
        val capability = catalog(boundOrigin)
        if (capability.length() == 0) return local()
        if (adoptionAuthorization != null) require(capability.getString("authorizationScope") == adoptionAuthorization) { "同步期间电脑授权已变化，请重新发送这条消息" }
        rememberModels(profile,hostKey,pair.identity,generation,capability)
        require(capability.has("extensionScope")) { "电脑没有返回当前助手权限目录" }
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
        val workspaceDeclarations = capability.getJSONArray("workspaceTools")
        if (boundOrigin == null) {
            require(workspaceDeclarations.length() == 0) { "工作区提交缺少原消息身份" }
            return AssistantTurnCapabilities(extensions = extensions, recordQuestion = recordQuestion, workspaceTools = emptyList(), completeWorkspaceReply = { it })
        }
        val scope = capability.getString("scope")
        val authorization = capability.getString("authorizationScope")
        require(scope.isNotBlank() && connected()) { "电脑连接已变化，请重新连接" }
        val notify = capability.optBoolean("notifications")
        fun verifyScope() {
            checkPeer(); checkOrigin(boundOrigin, localLibraryId())
            val latest = catalog(boundOrigin)
            check(latest.optString("scope") == scope && latest.optString("authorizationScope") == authorization) {
                "工作区绑定或授权已变化，请重新发送这条消息"
            }
        }
        val workspaceTools = (0 until workspaceDeclarations.length()).map { index ->
            val declaration = workspaceDeclarations.getJSONObject(index)
            val name = ToolSpec.fromDeclaration(declaration).name
            PhoneAssistantTool(declaration, WorkspaceAssistantProtocol.PROTOCOL, verifyScope = ::verifyScope) { arguments ->
                checkPeer()
                if (name == WorkspaceAssistantProtocol.SEND_REQUEST) {
                    val actual = synchronizeOriginal(profile, hostKey, pair.identity, boundOrigin, cancellation)
                    checkPeer(); checkOrigin(actual, localLibraryId())
                    require(actual == boundOrigin) { "同步期间原消息已变化，请重新发送" }
                    verifyScope()
                }
                val call = request("call").put("workspaceProtocol", WorkspaceAssistantProtocol.PROTOCOL).put("scope", scope).put("tool", name)
                    .put("origin", originJson(boundOrigin)).put("arguments", arguments)
                if (notify && name == WorkspaceAssistantProtocol.SEND_REQUEST) call.put("notify", true)
                val response = send(profile, call, hostKey, cancellation, expectedPeer = pair.identity)
                checkPeer(); checkOrigin(boundOrigin, localLibraryId())
                check(response?.optString("protocol") == "workspace-control-v1") { "电脑没有返回工作区回执" }
                if (response!!.has("error")) throw ApiException(response.getString("error"))
                val result = response.optJSONObject("value") ?: error("电脑返回了旧版工作区回执")
                require(result.opt("workspaceProtocol") == WorkspaceAssistantProtocol.PROTOCOL) { "工作区回执协议不匹配" }
                val status = ToolExecution.Status.valueOf(result.getString("status"))
                val waiting = result.opt("awaitingNotification") == true
                val project = result.opt("notificationProject") as? String
                require(!waiting || call.optBoolean("notify") && name == WorkspaceAssistantProtocol.SEND_REQUEST && status == ToolExecution.Status.SUCCEEDED && project == arguments.getString("project")) {
                    "电脑返回了其他工作区或未经登记的交付订阅"
                }
                if (waiting) changed()
                ToolExecution(result.getString("text"), waiting, project.takeIf { waiting }, status, errorCode = result.opt("errorCode") as? String)
            }
        }
        require(workspaceTools.map { it.spec.name }.distinct().size == workspaceTools.size) { "电脑返回了重复工作区工具" }
        return AssistantTurnCapabilities(extensions = extensions, recordQuestion = recordQuestion, workspaceTools = workspaceTools,
            completeWorkspaceReply = { it }, cardsThroughWorkspace = capability.optBoolean("cardsThroughWorkspace"))
    }

    private fun localLibraryId() = exchange.health().getString("library")
    private fun checkOrigin(origin: DispatchOrigin, library: String) {
        require(origin.libraryId == library && origin.conversationId == ASSISTANT_MAIN_CONVERSATION) { "原消息不属于当前个人库或会话" }
        com.mindtravel.reduction.data.storage.library.MessageId(origin.messageId)
    }
    private fun sameOriginal(before: DispatchOrigin, after: DispatchOrigin) = before.messageId == after.messageId && before.at == after.at &&
        before.conversationId == after.conversationId && before.attachments == after.attachments
    private fun originJson(origin: DispatchOrigin) = JSONObject().put("libraryId", origin.libraryId).put("conversationId", origin.conversationId)
        .put("messageId", origin.messageId).put("at", origin.at).put("attachments", origin.attachmentsJson())
    private fun checkedReceipt(value: JSONObject): JSONObject {
        when (value.opt("outcome")) {
            "saved" -> require((value.opt("displayed") as? String)?.isNotBlank() == true) { "未取得真实保存内容" }
            "cleared" -> {
                val at = value.opt("clearedAt")
                require((at is Long || at is Int) && (at as Number).toLong() > 0) { "未取得真实清空截止" }
            }
            else -> error("通知缺少持久化回执")
        }
        return JSONObject(value.toString())
    }

    internal fun workspaceBriefing(profile:PcProfile,project:String,question:String):JSONObject {
        require(configuredProfile()==profile && pcGateway.isConnectedTo(profile)) { "请先连接已配对的电脑" }
        val result=taskView(profile,"chief-briefing",JSONObject().put("project",project).put("question",question)) as JSONObject
        require(configuredProfile()==profile && pcGateway.isConnectedTo(profile)) { "配对连接已变化，请重新选择主管" }
        return result
    }

    fun readTasks(operation:String, args:JSONObject):Any {
        val profile = configuredProfile()
        require(pcGateway.isConnectedTo(profile)) { "请先连接电脑" }
        require(operation in PhoneTaskOperations.phoneSends)
        return taskView(profile,operation,args)
    }


    fun drain(profile: PcProfile) {
        val hostKey=pcGateway.pairedHostKey(profile) ?: return
        val credential = credential(profile,hostKey) ?: return
        receiveWorkspaceNotifications(profile)
        questions.deliver(credential, { project -> taskView(profile,"chief-question-scope",JSONObject().put("project",project)) as String },
            { question -> taskView(profile,"register-question",question) as JSONObject })
    }

    private fun taskView(profile: PcProfile, operation: String, args: JSONObject): Any {
        val hostKey = requireNotNull(pcGateway.pairedHostKey(profile)) { "请先核对电脑连接" }
        val credential = credential(profile,hostKey) ?: error("请先在电脑授权手机工作区控制")
        val generation = connectionGeneration(profile)
        val sourceLibrary = localLibraryId()
        require(generation >= 0) { "电脑连接已停止，请重新连接" }
        val query = JSONObject().put("protocol","workspace-control-v1").put("operation","task")
            .put("credential",credential).put("action",operation).put("args",JSONObject(args.toString()))
        val response = send(profile,query,hostKey,expectedPeer=credential) ?: error("未收到工作区控制回执")
        require(connectionGeneration(profile) == generation && configuredProfile() == profile &&
            localLibraryId() == sourceLibrary && library(profile,hostKey)?.identity == credential) { "工作区控制回执的连接或个人库已变化" }
        if(response.has("error")) error(response.getString("error"))
        return response.get("value")
    }

    /** A failure the same request may be sent again for: the relay or tunnel did not deliver an answer. */
    private fun retryableTransport(error: Throwable) = error is NetworkException || error is PcTransportException ||
        (error is PcCommandFailed && error.result.exitCode in setOf(5, 6, 7, 18, 28, 52, 55, 56))

    /** [deferRetryable]: the caller retries transport failures and reports the connection lost only when it gives up. */
    private fun send(profile:PcProfile, payload:JSONObject, hostKey:String, cancellation:com.mindtravel.reduction.runtime.api.CancelSignal?=null,
                     reconnect:Boolean=false, expectedPeer:String?=null, deferRetryable:Boolean=false):JSONObject? {
        val generation = connectionGeneration(profile)
        if (generation < 0) throw ApiException("电脑连接已停止，请重新连接")
        return try {
            sendPacket(profile, payload, hostKey, cancellation, reconnect, expectedPeer)
        } catch (error: Exception) {
            endpoints.invalidate()
            val failure = when (error) {
                is org.json.JSONException -> ApiException("电脑返回了无效的控制回执", error)
                is java.io.IOException -> NetworkException("电脑连接传输中断", error)
                else -> error
            }
            if (!(deferRetryable && retryableTransport(failure))) connectionFailed(profile, generation, failure)
            throw failure
        }
    }

    private fun sendPacket(profile:PcProfile, payload:JSONObject, hostKey:String, cancellation:CancelSignal?,
                           reconnect:Boolean, expectedPeer:String?):JSONObject? {
        require(configuredProfile()==profile && (reconnect || pcGateway.isConnectedTo(profile))) { "电脑连接已变化" }
        val pair=library(profile,hostKey) ?: error("请先完成个人库直连配对")
        require(expectedPeer == null || pair.identity == expectedPeer) { "个人库配对已变化" }
        val request=exchange.controlRequest(pair,payload)
        val selected = endpoints.select(profile, hostKey, cancellation)
        require(selected.binding.peer == pair.identity) { "个人库配对已变化" }
        val raw = pcGateway.sendToPinnedHost(profile,hostKey,selected.endpoint.command(PhoneBackendRoute.CONTROL),request.packet.toString().toByteArray(Charsets.UTF_8),cancellation)
        require(configuredProfile() == profile && pcGateway.isConnectedTo(profile) && pcGateway.pairedHostKey(profile) == hostKey &&
            connectionGeneration(profile) == selected.binding.generation) { "控制回执的连接已变化" }
        require(library(profile,hostKey)?.identity == pair.identity && localLibraryId() == selected.binding.local) { "控制回执的个人库配对已变化" }
        if(raw.isBlank()) throw NetworkException("电脑没有返回控制回执")
        return exchange.controlReply(request,JSONObject(raw))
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
        val COMMAND get() = PhoneBackendEndpoint.configured.command(PhoneBackendRoute.CONTROL)
    }
}
