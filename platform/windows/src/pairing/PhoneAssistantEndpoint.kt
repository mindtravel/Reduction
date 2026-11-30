package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.model.chat.ToolSpec
import com.mindtravel.reduction.model.chat.HarnessProtocol
import com.mindtravel.reduction.model.chat.ChatGateway
import com.mindtravel.reduction.model.chat.PairedModelRole
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.workflow.ChiefAttachment
import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.diagnostics.DiagnosticContext
import com.mindtravel.reduction.diagnostics.DiagnosticLog
import com.mindtravel.reduction.model.chat.DiagnosticModelData
import com.mindtravel.reduction.core.settings.ModelPlugins
import com.mindtravel.reduction.desktop.integrations.writePrivateText
import com.mindtravel.reduction.feature.chat.model.tools.DelegateTaskTool
import com.mindtravel.reduction.feature.chat.model.tools.CardReadTools
import org.json.JSONArray
import org.json.JSONException
import com.mindtravel.reduction.model.chat.ModelTransport
import com.mindtravel.reduction.model.chat.ModelStreamingTransport
import com.mindtravel.reduction.model.chat.ModelTransportResponse
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Semaphore

/** The paired phone may invoke the same narrowly scoped tool as the desktop Assistant. */
internal class PhoneAssistantEndpoint(
    config: File,
    private val settings: () -> AppSettings,
    private val workspaceScope: (String) -> String,
    private val libraryIdentity: () -> String?,
    private val pendingNotifications: (String) -> JSONArray = { JSONArray() },
    private val acknowledgeNotification: (String, String) -> Boolean = { _, _ -> false },
    private val queryCodex: ModelTransport? = null,
    private val queryDot: ModelTransport? = null,
    private val streamDot: ModelStreamingTransport? = null,
    private val apiGateway: ChatGateway? = null,
    private val packages: com.mindtravel.reduction.core.settings.CapabilityPackages? = null,
    private val diagnosticLog: () -> DiagnosticLog? = { DiagnosticLog.current },
    private val assistantTools: () -> AssistantToolBinding,
    private val taskView:(String,JSONObject)->Any,
    private val createTool: (AppSettings, AssistantWorkspaceAccess, String, String, ChiefNotificationTarget?, ChiefDispatchOrigin?) -> DelegateTaskTool?
) {
    private val digestFile = File(config, "workspace-control.sha256")
    private val dotSlot = Semaphore(1)
    private val phoneDotStreams = PhoneDotStreams(dotSlot, 8 * 1024 * 1024)
    private val apiStreams = PhoneDotStreams(dotSlot)
    private val modelClaims = PhoneModelRequestClaims(File(config, "phone-model-requests"))
    private val modelScopeKey = javax.crypto.spec.SecretKeySpec(ByteArray(32).also(java.security.SecureRandom()::nextBytes),"HmacSHA256")
    private var activeQuery: CancelSignal? = null
    private data class PairedPhone(val digest: String, val generation: UUID, val identity: String) {
        val source get() = "phone/$generation"
    }
    @Volatile private var pairedPhone = runCatching {
        val lines = digestFile.readText().trim().lines()
        val hash = lines.first().takeIf(CREDENTIAL::matches) ?: return@runCatching null
        require(lines.size == 3)
        val generation=UUID.fromString(lines[1])
        val identity = lines[2].also { require(CREDENTIAL.matches(it)) }
        PairedPhone(hash, generation, identity)
    }.getOrNull()

    @Synchronized
    fun manage(action: String, peer: String? = null): JSONObject = when (action) {
        "status" -> status()
        "grant" -> {
            val identity = requireNotNull(libraryIdentity()) { "请先连接并配对手机的个人库" }
            require(peer == digest(identity)) { "已配对手机发生变化，请重新查看授权状态" }
            authorizeLibraryPeer(identity)
            status()
        }
        "revoke" -> {
            writePrivateText(digestFile.toPath(), "")
            pairedPhone = null
            cancelModelRequests()
            status()
        }
        else -> error("未知的手机授权操作")
    }

    private fun status(): JSONObject {
        val identity = libraryIdentity()
        val grant = pairedPhone
        return JSONObject().put("peer", identity?.let(::digest))
            .put("paired", identity != null && grant != null && grant.identity == identity)
    }

    fun activeSource(): String? = pairedPhone?.takeIf { it.identity == libraryIdentity() }?.source

    private fun saveGrant(phone: PairedPhone) {
        val record = listOf(phone.digest, phone.generation.toString(), requireNotNull(phone.identity))
        writePrivateText(digestFile.toPath(), record.joinToString("\n", postfix = "\n"))
        if (pairedPhone?.generation != phone.generation) cancelModelRequests()
        pairedPhone = phone
    }

    private fun cancelModelRequests() {
        activeQuery?.cancel()
        phoneDotStreams.cancelAll()
        apiStreams.cancelAll()
    }

    /** Only the local desktop settings or a completed owner-approved bootstrap can call this. */
    @Synchronized
    fun authorizeLibraryPeer(identity: String) {
        require(CREDENTIAL.matches(identity) && identity == libraryIdentity()) { "当前配对的手机已经变化" }
        if (pairedPhone?.identity == identity) return
        saveGrant(PairedPhone(digest(identity), UUID.randomUUID(), identity))
    }

    @Synchronized
    private fun authorized(identity: String, payload: JSONObject): PairedPhone? {
        val grant = pairedPhone ?: return null
        if (identity != libraryIdentity()) return null
        return grant.takeIf { it.identity == identity && payload.optString("credential") == identity }
    }

    @Synchronized
    private fun <T> withAuthorization(phone: PairedPhone, action: () -> T): T {
        require(phone == pairedPhone && phone.identity == libraryIdentity()) { "手机授权已撤销" }
        return action()
    }

    private fun matches(actual: String, expected: String?) = expected != null && MessageDigest.isEqual(
        actual.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8)
    )

    private data class Selection(val scope: String, val function: JSONObject, val tool: DelegateTaskTool)

    private fun forwardContext(phone: PairedPhone, id: UUID?, provider: String, original: String): DiagnosticContext? {
        val log = diagnosticLog() ?: return null
        val traceId = if (id == null) "phone-model-" + UUID.randomUUID() else "phone-model-${phone.generation}-$id"
        val packet = JSONObject(original)
        val requestDigest = DiagnosticModelData.requestDigest(packet)
        val links = JSONArray().put(JSONObject().put("type", "paired_transport")
            .put("peerHash", digest(phone.identity)).putOpt("transportRequestId", id?.toString())
            .put("requestDigest", requestDigest).put("remoteObserved", false))
        return log.context(traceId, "model.phone.forward", JSONObject().put("source", phone.source)
            .put("authenticatedSource", phone.source).put("pairingGeneration", digest(phone.identity))
            .put("pairingGenerationScope", "sealed_pair_identity_sha256").put("authorizationGeneration", phone.generation.toString())
            .put("peerHash", digest(phone.identity)).put("provider", provider)
            .put("model", packet.optString("model", "transport-control")).put("providerVersion", "unknown")
            .put("versionStatus", "not_observed").put("requestId", id?.toString() ?: UUID.randomUUID().toString())
            .put("attempt", 1).put("originKnown", false).put("requestDigest", requestDigest)
            .putOpt("transportRequestId", id?.toString()), links = links).also {
            it.registerSecrets(phone.identity)
            it.event("trace.started", JSONObject().put("profile", "phone_forward").put("profileVersion", 2)
                .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", true)))
        }
    }

    /** Called only inside the authenticated execution, once per actual upstream invocation. */
    private fun forwardModel(phone: PairedPhone, id: UUID?, provider: String, original: String, body: String,
                             delta: (String) -> Unit = {}, suppliedContext: DiagnosticContext? = null,
                             query: (DiagnosticContext?, (String) -> Unit) -> String): String {
        val context = suppliedContext ?: forwardContext(phone, id, provider, original)
        context?.event("phone.model.request", JSONObject().put("boundary", "authenticated_phone.input")
            .put("body", DiagnosticModelData.packet(context, original)).put("remoteInternalState", "not_observed"))
        context?.event("model.wire.request", JSONObject().put("boundary", "phone.forward.transport.send")
            .put("body", DiagnosticModelData.packet(context, body)).put("serializedBytes", body.toByteArray(Charsets.UTF_8).size))
        val started = System.nanoTime()
        val partial = StringBuilder()
        fun publicPartial() = if (provider in setOf("gpt-dot", "codex")) DiagnosticModelData.responseText(partial.toString()) else partial.toString()
        try {
            val result = query(context) { text -> partial.append(text); delta(text) }
            val transport = runCatching { ModelTransportResponse.fromJson(JSONObject(result)) }.getOrNull()
            context?.event("phone.model.response", JSONObject().put("boundary", "phone.forward.transport.return")
                .put("packets", DiagnosticModelData.response(context, transport?.body ?: result))
                .putOpt("httpStatus", transport?.statusCode).put("partialText", publicPartial())
                .put("elapsedNs", System.nanoTime() - started).put("modelCompletionValidated", false), "returned")
            return result
        } catch (error: Exception) {
            context?.failure("phone.model.failure", error, JSONObject().put("partialText", publicPartial())
                .put("elapsedNs", System.nanoTime() - started))
            throw error
        }
    }

    private fun questionBinding(phone: PairedPhone, scope: String) =
        digest(JSONArray(listOf(phone.source,scope)).toString())

    private fun select(phone: PairedPhone, turn: String, text: String, target: ChiefNotificationTarget? = null,
                       origin: ChiefDispatchOrigin? = null): Selection? {
        val current = settings()
        val access = AssistantWorkspaceAccess.resolve(current, workspaceScope)
        val requestTurn = "phone-control/${phone.generation}/$turn"
        val tool = createTool(current, access, requestTurn, text, target, origin)
            ?: return null
        val function = tool.spec.toJson().getJSONObject("function")
        val input = JSONArray(listOf(phone.source, turn, access.version(), function.getJSONObject("parameters")))
        val scope = digest(input.toString())
        return Selection(scope, function, tool)
    }

    fun handle(identity: String, payload: JSONObject, size: Int): JSONObject {
        val response = JSONObject().put("protocol", PROTOCOL)
        val operation = payload.opt("operation")
        val limit = if (operation in setOf("dot-response", "dot-start", "codex-start", "api-start")) MAX_MODEL_BYTES else MAX_REQUEST_BYTES
        if (size > limit) return response.put("error", "手机请求过长")
        return try {
            val phone = authorized(identity, payload) ?: return if (operation == "catalog") response.put("value", JSONObject())
                else response.put("error", "请在电脑的「手机委派授权」中授权这台手机，再重试")
            if (operation in setOf("dot-start", "dot-read", "dot-close", "codex-start", "codex-read", "codex-close", "api-start", "api-read", "api-close")) {
                val common = setOf("protocol", "operation", "credential", "id")
                val id = UUID.fromString(payload.getString("id"))
                require(id.toString() == payload.getString("id"))
                val value = when (operation) {
                    "api-start" -> {
                        require(payload.keySet() == common + "request")
                        JSONObject().put("scope",startApi(phone,id,payload.getJSONObject("request")))
                    }
                    "api-read" -> {
                        require(payload.keySet() == common + "offset")
                        apiStreams.read(phone.generation,id,payload.getInt("offset"))
                    }
                    "api-close" -> {
                        require(payload.keySet() == common)
                        apiStreams.cancel(phone.generation,id)
                        JSONObject()
                    }
                    "codex-start" -> {
                        require(payload.keySet() == common + setOf("request", "responseFormat") &&
                            payload.optString("responseFormat") == ModelTransportResponse.FORMAT) { "模型传输格式不匹配，请更新配对两端" }
                        val query = requireNotNull(queryCodex) { "电脑端暂未启用 Codex 转发" }
                        val request = payload.getJSONObject("request")
                        require(!request.has("metadata")) { "手机 Codex 模型请求含未知参数" }
                        validateModelRequest(request, "codex")
                        val body = request.toString()
                        withAuthorization(phone) {
                            phoneDotStreams.start(phone.generation, id, DiagnosticModelData.requestDigest(request),
                                checkCurrent = { withAuthorization(phone) {} },
                                diagnostic = { forwardContext(phone, id, "codex", body) },
                                claim = { modelClaims.claim(phone.generation, id, DiagnosticModelData.requestDigest(request)) }) { signal, _, trace ->
                                forwardModel(phone, id, "codex", body, body, suppliedContext = trace) { context, _ ->
                                    query(body.toByteArray(Charsets.UTF_8), signal, context).toJson().toString()
                                }
                            }
                        }
                        JSONObject().put("responseFormat", ModelTransportResponse.FORMAT)
                    }
                    "dot-start" -> {
                        require(payload.keySet() == common + setOf("request", "responseFormat") &&
                            payload.optString("responseFormat") == ModelTransportResponse.FORMAT) { "模型传输格式不匹配，请更新配对两端" }
                        val query = requireNotNull(streamDot) { "电脑端暂未启用 GPT-Dot 转发" }
                        val request = payload.getJSONObject("request")
                        val original = request.toString()
                        val lease = scopeDotRequest(request, phone.generation)
                        val body = request.toString()
                        withAuthorization(phone) {
                            phoneDotStreams.start(phone.generation, id, DiagnosticModelData.requestDigest(JSONObject(original)),
                                checkCurrent = { withAuthorization(phone) {} },
                                diagnostic = { forwardContext(phone, id, "gpt-dot", original) },
                                claim = { modelClaims.claim(phone.generation, id, DiagnosticModelData.requestDigest(JSONObject(original))) }) { signal, delta, trace ->
                                forwardModel(phone, id, "gpt-dot", original, body, delta, trace) { context, received ->
                                    val fragments = StringBuilder()
                                    val result = query(body.toByteArray(Charsets.UTF_8), signal, context) { part ->
                                        fragments.append(part)
                                        while (true) {
                                            val end = fragments.indexOf("\n")
                                            if (end < 0) break
                                            received(restoreLeaseBody(fragments.substring(0, end), lease) + "\n")
                                            fragments.delete(0, end + 1)
                                        }
                                    }
                                    if (fragments.isNotEmpty()) received(restoreLeaseBody(fragments.toString(), lease))
                                    result.withBody(restoreLeaseBody(result.body, lease)).toJson().toString()
                                }
                            }
                        }
                        JSONObject().put("responseFormat", ModelTransportResponse.FORMAT)
                    }
                    "dot-read", "codex-read" -> {
                        require(payload.keySet() == common + "offset")
                        phoneDotStreams.read(phone.generation, id, payload.getInt("offset"))
                    }
                    else -> {
                        require(payload.keySet() == common)
                        phoneDotStreams.cancel(phone.generation, id)
                        JSONObject()
                    }
                }
                return withAuthorization(phone) { response.put("value", value) }
            }
            if (operation == "dot-response") {
                require(payload.keySet() == setOf("protocol", "operation", "credential", "request", "responseFormat") &&
                    payload.optString("responseFormat") == ModelTransportResponse.FORMAT) { "模型传输格式不匹配，请更新配对两端" }
                val query = requireNotNull(queryDot) { "电脑端暂未启用 GPT-Dot 转发" }
                val request = payload.getJSONObject("request")
                val original = request.toString()
                val lease = scopeDotRequest(request,phone.generation)
                val signal = withAuthorization(phone) {
                    check(dotSlot.tryAcquire()) { "电脑上的 GPT-Dot 正在处理手机请求，请稍后重试" }
                    CancelSignal().also { activeQuery = it }
                }
                try {
                    signal.ensureActive()
                    val body = request.toString()
                    val result = forwardModel(phone, null, "gpt-dot", original, body) { context, _ ->
                        query(body.toByteArray(Charsets.UTF_8), signal, context).toJson().toString()
                    }
                    return withAuthorization(phone) { response.put("value", ModelTransportResponse.fromJson(JSONObject(result)).let { it.withBody(restoreLeaseBody(it.body,lease)).toJson().toString() }) }
                } finally {
                    synchronized(this) {
                        activeQuery = null
                        dotSlot.release()
                    }
                }
            }
            if (operation == "task") {
                require(payload.keySet() == setOf("protocol","operation","credential","action","args"))
                return withAuthorization(phone) {
                    response.put("value", task(phone, payload.getString("action"), payload.getJSONObject("args")))
                }
            }
            if (operation == "notifications") {
                require(payload.keySet() == setOf("protocol", "operation", "credential")) { "通知查询格式无效" }
                return withAuthorization(phone) {
                    response.put("value",pendingNotifications(phone.source)).put("apiModels",apiModelCatalog())
                }
            }
            if (operation == "ack-notification") {
                require(payload.keySet() == setOf("protocol", "operation", "credential", "id")) { "通知确认格式无效" }
                val id = (payload.opt("id") as? String)?.takeIf(CREDENTIAL::matches) ?: error("通知标识无效")
                return response.put("value", withAuthorization(phone) { acknowledgeNotification(phone.source, id) })
            }
            val turn = payload.opt("turn") as? String ?: error("缺少手机话轮标识")
            require(TURN.matches(turn)) { "手机话轮标识无效" }
            val text = if (payload.has("text")) payload.opt("text") as? String
                ?: error("用户原话应为文本") else ""
            when (operation) {
                "catalog" -> {
                    require(payload.keySet().all { it in setOf("protocol", "operation", "turn", "text", "credential") }) {
                        "手机委派目录请求含未知字段"
                    }
                    val selected = withAuthorization(phone) { select(phone, turn, text) }
                    val value = if (selected == null) JSONObject() else
                        JSONObject().put("scope", selected.scope).put("tool", selected.function).put("notifications", true)
                    return withAuthorization(phone) {
                        val bound = assistantTools()
                        response.put("value", value.put("codexModels", queryCodex != null).put("apiModels",apiModelCatalog())
                            .put("extensionScope", bound.scope(phone.source, turn)).put("extensions", JSONArray(bound.registry.specs().map { it.toResponsesJson() }))
                            .put("assistantQuestionScope",questionBinding(phone, "")))
                    }
                }
                "extension-call" -> withAuthorization(phone) {
                    require(payload.keySet() == setOf("protocol","operation","credential","turn","scope","tool","arguments"))
                    val bound = assistantTools()
                    require(payload.getString("scope") == bound.scope(phone.source, turn)) { "桌面工具或手机授权已变化" }
                    val result = bound.registry.executeWithOutcome(payload.getString("tool"), payload.getJSONObject("arguments").toString())
                    withAuthorization(phone) {
                        response.put("value", JSONObject().put("text",result.text).put("status",result.status.name).put("errorCode",result.errorCode))
                    }
                }
                "call" -> {
                    require(payload.keySet().all { it in setOf("protocol", "operation", "turn", "text", "scope", "arguments",
                        "credential", "notify", "originMessageId", "originAt", "attachments") }) {
                        "手机委派调用含未知字段"
                    }
                    val scope = payload.opt("scope") as? String ?: error("缺少工作区绑定版本")
                    val arguments = payload.optJSONObject("arguments") ?: error("手机委派参数应为对象")
                    val notify = payload.opt("notify") ?: false
                    require(notify is Boolean) { "通知选项格式无效" }
                    val origin = if (notify || payload.has("originMessageId") || payload.has("originAt") || payload.has("attachments")) {
                        val message = payload.opt("originMessageId") as? String ?: error("缺少原始消息标识")
                        require(message.isNotBlank()) { "原始消息标识无效" }
                        val at = when (val stamp = payload.opt("originAt")) {
                            is Long -> stamp
                            is Int -> stamp.toLong()
                            else -> error("缺少原始消息时间")
                        }
                        val attachments = if (payload.has("attachments")) {
                            val rows = payload.optJSONArray("attachments") ?: error("附件清单格式无效")
                            require(rows.length() <= ChiefAttachment.MAX_FILES) { "消息附件最多四份" }
                            (0 until rows.length()).map { ChiefAttachment.fromJson(rows.getJSONObject(it)) }
                        } else emptyList()
                        ChiefDispatchOrigin(message, at, attachments)
                    } else null
                    val target = if (notify) requireNotNull(origin).let { ChiefNotificationTarget(phone.source, turn, it.messageId, it.at) } else null
                    val result = withAuthorization(phone) {
                        val selected = select(phone, turn, text, target, origin)
                        require(selected != null && selected.scope == scope) { "工作区绑定或委派权限已变化，请重新发送这条消息" }
                        selected.tool.executeWithOutcome(arguments.toString())
                    }
                    response.put("value", result.text).apply {
                        if (result.awaitingNotification && target != null) put("awaitingNotification", true)
                    }
                }
                else -> response.put("error", "未知的手机委派操作")
            }
        } catch (e: com.mindtravel.reduction.core.NetworkException) {
            response.put("error", e.message?.take(240) ?: "电脑无法连接 GPT-Dot")
        } catch (_: JSONException) {
            response.put("error", "手机委派参数格式有误")
        } catch (e: IllegalArgumentException) {
            response.put("error", e.message?.take(240) ?: "手机委派参数无效")
        } catch (e: IllegalStateException) {
            response.put("error", e.message?.take(240) ?: "电脑暂时无法委派")
        } catch (_: Exception) {
            response.put("error", "电脑暂时无法委派，请稍后重试")
        }
    }

    private fun apiModelCatalog(): JSONObject {
        val result = JSONObject()
        if (apiGateway == null) return result
        val roles = settings().roleModels
        for (role in PairedModelRole.entries) {
            val selected = role.select(roles)
            if (com.mindtravel.reduction.core.settings.ModelProfileResolver.resolve(selected).canServePaired)
                result.put(role.wire,JSONObject().put("profile",selected.plugin).put("model",selected.model()))
        }
        return result
    }

    private fun startApi(phone: PairedPhone, id: UUID, request: JSONObject): String {
        require(request.keySet().all { it in setOf("profile","model","inference","scope") })
        val inference = request.getJSONObject("inference")
        require(inference.keySet().all { it in setOf("version","role","messages","tools","tool_choice") }) { "手机推理请求含未知字段" }
        val role = PairedModelRole.entries.singleOrNull { it.wire == inference.getString("role") }
            ?: throw IllegalArgumentException("手机只能使用助手或主管的对话模型")
        val gateway = requireNotNull(apiGateway) { "电脑未启用手机 API 模型转发" }
        val roles = settings().roleModels
        val selected = role.select(roles)
        val plugin = selected.plugin
        val provider = ModelPlugins.profile(plugin)?.provider
        require(com.mindtravel.reduction.core.settings.ModelProfileResolver.resolve(selected).canServePaired &&
            request.getString("profile") == plugin && request.getString("model") == selected.model()) { "手机与电脑所选角色的 API 模型不匹配" }
        val api = requireNotNull(selected.api())
        // The next model round must retain this grant generation and this exact desktop role configuration.
        val scope = javax.crypto.Mac.getInstance("HmacSHA256").run {
            init(modelScopeKey)
            val inputs = JSONArray(listOf(phone.source,role.wire,plugin,api.toJson(),
                packages?.installed()?.singleOrNull { it.id == plugin }?.epoch))
            doFinal(inputs.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }
        if (request.has("scope")) require(matches(request.getString("scope"),scope)) { "手机授权或电脑模型已变化，请重新发起对话" }
        val binding = ModelPlugins.checkBinding(plugin)
        val tools = inference.optJSONArray("tools")?.objects().orEmpty().map(ToolSpec::fromDeclaration).map { it.name }
        val previous = inference.getJSONArray("messages").objects().flatMap { message ->
            message.optJSONArray("tool_calls")?.objects().orEmpty().map { it.getJSONObject("function").getString("name") }
        }
        fun checkCurrent() = withAuthorization(phone) {
            binding()
            val current = role.select(settings().roleModels)
            check(current.plugin == plugin && current.api() == api && !current.missingApi()) { "电脑角色模型配置已变化" }
            val declared = tools + previous
            val permitted = if (role == PairedModelRole.CHIEF) declared.all { it in CardReadTools.names } else
                assistantTools().let { bound -> declared.all(bound::permitsInferenceTool) }
            require(permitted) { "手机只能声明当前角色可用的对话工具" }
        }
        checkCurrent()
        withAuthorization(phone) {
            apiStreams.start(phone.generation,id,DiagnosticModelData.requestDigest(request),::checkCurrent,
                diagnostic = { forwardContext(phone, id, requireNotNull(provider).id, request.toString()) },
                claim = { modelClaims.claim(phone.generation, id, DiagnosticModelData.requestDigest(request)) }) { signal, delta, trace ->
                try {
                    forwardModel(phone, id, requireNotNull(provider).id, request.toString(), inference.toString(), delta, trace) { context, received ->
                        val forwarding = object : ChatGateway {
                            override fun stream(request: com.mindtravel.reduction.model.chat.ChatRequest,
                                                onEvent: (com.mindtravel.reduction.model.chat.ChatStreamEvent) -> Unit) =
                                gateway.stream(request.copy(diagnostic = context), onEvent)
                        }
                        HarnessProtocol.respond(inference,roles,forwarding,signal,received).toString()
                    }
                } catch (_: com.mindtravel.reduction.core.NetworkException) {
                    throw com.mindtravel.reduction.core.NetworkException("电脑无法连接已授权的 API 模型")
                }
            }
        }
        return scope
    }

    private fun task(phone: PairedPhone, action: String, args: JSONObject): Any {
        fun binding(scope: String) = if (scope.isBlank()) "" else questionBinding(phone,scope)
        return when (action) {
            "chief-briefing" -> (taskView(action, args) as JSONObject).apply {
                put("scope", binding(getString("scope")))
            }
            "chief-question-scope" -> if (args.getString("project").isEmpty()) questionBinding(phone,"")
                else binding(taskView(action, args) as String)
            "register-question" -> {
                val project = args.getString("project")
                val scope = if (project.isEmpty()) "" else workspaceScope(project).also { require(it.isNotBlank()) { "工作区已变化" } }
                require(args.getString("scope") == questionBinding(phone,scope)) { "工作区或手机授权已变化" }
                taskView(action, JSONObject(args.toString()).put("scope", scope))
            }
            else -> taskView(action, args)
        }
    }

    private data class Lease(val phone: String, val upstream: String)

    private fun scopeDotRequest(request:JSONObject, generation:UUID): Lease? {
        fun lease(token:String): Lease {
            require(token.matches(Regex("[0-9a-f]{32}"))) { "手机工具会话标识无效" }
            val scoped=UUID.nameUUIDFromBytes(("workspace-control/"+generation+"/"+token).toByteArray(Charsets.US_ASCII)).toString().replace("-","")
            return Lease(token,scoped)
        }
        if (request.has("dots_release_tool_lease")) {
            require(request.keySet() == setOf("dots_release_tool_lease"))
            val entry=lease(request.getString("dots_release_tool_lease"))
            request.put("dots_release_tool_lease",entry.upstream)
            return entry
        }
        validateModelRequest(request, "gpt-dot")
        val metadata=request.optJSONObject("metadata") ?: return null
        require(request.optJSONArray("tools")?.length()?.let { it>0 }==true)
        if (metadata.keySet()==setOf("dots_tool_lifetime")) {
            require(metadata.getString("dots_tool_lifetime")=="response")
            return null
        }
        require(metadata.keySet()==setOf("dots_tool_lease"))
        return lease(metadata.getString("dots_tool_lease")).also { metadata.put("dots_tool_lease",it.upstream) }
    }

    private fun restoreLeaseBody(raw:String, lease:Lease?):String {
        if (lease==null || !raw.contains(lease.upstream)) return raw
        return raw.split('\n').joinToString("\n") { line ->
            val prefix = if (line.startsWith("data: ")) "data: " else ""
            val frame=runCatching { JSONObject(line.removePrefix(prefix)) }.getOrNull()
            val metadata=frame?.optJSONObject("response")?.optJSONObject("metadata") ?: frame?.optJSONObject("metadata")
            if (metadata?.optString("dots_tool_lease") != lease.upstream) line else {
                metadata.put("dots_tool_lease",lease.phone)
                prefix + frame.toString()
            }
        }
    }

    private fun validateModelRequest(request: JSONObject, provider: String) {
        val bound = assistantTools()
        val model = request.opt("model") as? String
        val allowedFields = setOf("model", "stream", "input", "tools", "metadata", "tool_choice", "reasoning") +
            if (provider == "gpt-dot") setOf("instructions") else emptySet()
        require(request.keySet().all { it in allowedFields } &&
            request.opt("stream") == true && model != null &&
            model in ModelPlugins.hostedModels(provider).values) { "手机只可请求所选插件已安装的模型" }
        if (provider == "gpt-dot") require(request.opt("instructions") == com.mindtravel.reduction.model.chat.GptDotHostPermissions.instructions) {
            "手机 GPT-Dot 请求缺少当前宿主权限说明"
        }
        if (request.has("metadata")) request.getJSONObject("metadata")
        if (request.has("tool_choice")) require(request.getString("tool_choice")=="required" && request.has("tools"))
        if (request.has("reasoning")) {
            val reasoning=request.getJSONObject("reasoning")
            require(reasoning.keySet()==setOf("effort") && reasoning.getString("effort") in setOf("low","medium","high","xhigh"))
        }
        val input = request.getJSONArray("input")
        require(input.length() > 0) { "手机模型请求缺少对话内容" }
        for (i in 0 until input.length()) {
            val item = input.getJSONObject(i)
            when (item.opt("type")) {
                "function_call" -> require(item.keySet() == setOf("type", "call_id", "name", "arguments") &&
                    bound.permitsInferenceTool(item.optString("name")) && item.opt("call_id") is String && item.opt("arguments") is String)
                "function_call_output" -> require(item.keySet() == setOf("type", "call_id", "output") &&
                    item.opt("call_id") is String && item.opt("output") is String)
                else -> {
                    require(item.keySet() == setOf("role", "content") &&
                        item.opt("role") in setOf("system", "user", "assistant")) { "手机模型对话格式无效" }
                    val content = item.getJSONArray("content")
                    for (j in 0 until content.length()) {
                        val part = content.getJSONObject(j)
                        when (part.opt("type")) {
                            "input_text", "output_text" -> require(part.keySet() == setOf("type", "text") && part.opt("text") is String)
                            "input_image" -> require(part.keySet() == setOf("type", "image_url") &&
                                (part.opt("image_url") as? String)?.let(IMAGE_DATA::containsMatchIn) == true)
                            else -> error("手机模型对话只能包含文本和附带图片")
                        }
                    }
                }
            }
        }
        if (request.has("tools")) {
            val tools = request.getJSONArray("tools")
            val names = mutableSetOf<String>()
            for (i in 0 until tools.length()) {
                val tool = tools.getJSONObject(i)
                val name = tool.getString("name")
                require(bound.permitsInferenceTool(name) && names.add(name) &&
                    tool.keySet() == setOf("type", "name", "description", "parameters", "strict") &&
                    tool.opt("type") == "function" && tool.opt("strict") == false &&
                    tool.opt("description") is String && tool.opt("parameters") is JSONObject) { "手机模型工具清单无效" }
            }
        }
    }

    companion object {
        const val PROTOCOL = "workspace-control-v1"
        private const val MAX_REQUEST_BYTES = 256 * 1024
        private const val MAX_MODEL_BYTES = 12 * 1024 * 1024
        private val IMAGE_DATA = Regex("^data:image/(png|jpeg|webp|gif);base64,")
        private val CREDENTIAL = Regex("[0-9a-f]{64}")
        private val TURN = Regex("[A-Za-z0-9._:-]{1,128}")
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
