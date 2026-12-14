package com.mindtravel.reduction.app.desktophost.pairing

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.chat.protocol.HarnessProtocol
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import com.mindtravel.reduction.runtime.model.PairedModelRole
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol
import com.mindtravel.reduction.runtime.api.workflow.PhoneTaskOperations
import com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.runtime.http.DiagnosticModelData
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.plugin.tool.support.writePrivateText
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import org.json.JSONArray
import org.json.JSONException
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Semaphore

internal data class PhoneWorkspaceTurn(val source: String, val turn: String, val origin: DispatchOrigin,
                                      val notify: Boolean, val authorization: WorkspaceAuthorization) {
    val requestTurn get() = "phone-control/" + source.removePrefix("phone/") + "/" + turn
}

/** The paired phone invokes the real, turn-bound Assistant workspace tool group. */
internal class PhoneAssistantEndpoint @JvmOverloads constructor(
    config: File,
    private val settings: () -> AppSettings,
    private val workspaceScope: (String) -> String,
    private val libraryIdentity: () -> String?,
    private val sourceLibraryId: () -> String,
    private val pendingNotifications: (String) -> JSONArray = { JSONArray() },
    private val acknowledgeNotification: (String, String, JSONObject?) -> Boolean = { _, _, _ -> false },
    private val apiGateway: ChatGateway? = null,
    private val diagnosticLog: () -> DiagnosticLog? = { DiagnosticLog.current },
    private val assistantTools: () -> AssistantToolBinding,
    private val taskView:(String,JSONObject)->Any,
    private val taskControl: ((String, JSONObject, WorkspaceAuthorization) -> Any)? = null,
    private val harnessActivation: () -> String = { "" },
    private val cardsThroughWorkspace: () -> Boolean = { false },
    private val workspaceAccess: (AppSettings) -> AssistantWorkspaceAccess = { AssistantWorkspaceAccess.resolve(it, workspaceScope) },
    private val taskRoles: () -> JSONObject? = { null },
    private val createWorkspaceTools: (AppSettings, AssistantWorkspaceAccess, PhoneWorkspaceTurn) -> AssistantToolsBinding
) {
    private val digestFile = File(config, "workspace-control.sha256")
    private val apiStreams = PhoneDotStreams(Semaphore(1))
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

    /** Short authorization lease for the delivery Hub; action must not await runtime work. */
    @Synchronized
    internal fun <T> withCurrentPeer(action: (String?) -> T): T = action(activeSource())

    private fun saveGrant(phone: PairedPhone) {
        val record = listOf(phone.digest, phone.generation.toString(), requireNotNull(phone.identity))
        writePrivateText(digestFile.toPath(), record.joinToString("\n", postfix = "\n"))
        if (pairedPhone?.generation != phone.generation) cancelModelRequests()
        pairedPhone = phone
    }

    private fun cancelModelRequests() {
        activeQuery?.cancel()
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

    private data class Selection(val scope: String, val authorizationScope: String, val declarations: JSONArray, val registry: ToolRegistry,
                                 val authorization: WorkspaceAuthorization)

    private fun forwardContext(phone: PairedPhone, id: UUID?, provider: String, original: String): DiagnosticSpan? {
        val log = diagnosticLog() ?: return null
        val traceId = if (id == null) "phone-model-" + UUID.randomUUID() else "phone-model-${phone.generation}-$id"
        val packet = JSONObject(original)
        val requestDigest = DiagnosticModelData.requestDigest(packet)
        val links = JSONArray().put(JSONObject().put("type", "paired_transport")
            .put("peerHash", digest(phone.identity)).putOpt("transportRequestId", id?.toString())
            .put("requestDigest", requestDigest).put("remoteObserved", false))
        return log.span(traceId, "model.phone.forward", JSONObject().put("source", phone.source)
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
                             delta: (String) -> Unit = {}, suppliedContext: DiagnosticSpan? = null,
                             query: (DiagnosticSpan?, (String) -> Unit) -> String): String {
        val context = suppliedContext ?: forwardContext(phone, id, provider, original)
        context?.event("phone.model.request", JSONObject().put("boundary", "authenticated_phone.input")
            .put("body", DiagnosticModelData.packet(context, original)).put("remoteInternalState", "not_observed"))
        context?.event("model.wire.request", JSONObject().put("boundary", "phone.forward.transport.send")
            .put("body", DiagnosticModelData.packet(context, body)).put("serializedBytes", body.toByteArray(Charsets.UTF_8).size))
        val started = System.nanoTime()
        val partial = StringBuilder()
        fun publicPartial() = partial.toString()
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
        digest(JSONArray(listOf(phone.source,scope,harnessActivation())).toString())

    private fun authorizationScope(phone: PairedPhone, access: AssistantWorkspaceAccess, library: String) =
        digest(JSONArray(listOf(WORKSPACE_PROTOCOL, phone.source, library, access.version(), harnessActivation())).toString())

    private fun taskAuthorization(phone: PairedPhone, controlArgs: JSONObject? = null): WorkspaceAuthorization {
        val (library, version, activation) = withAuthorization(phone) {
            val activation = harnessActivation()
            val access = workspaceAccess(settings())
            if (controlArgs != null) {
                val project = controlArgs.getString("project")
                val expected = access.bindings.singleOrNull { it.first.projectId == project }?.second
                require(!expected.isNullOrEmpty() && controlArgs.opt("scope") == expected) { "工作区绑定或授权已变化" }
            }
            require(activation == harnessActivation()) { "任务 Harness 已变化" }
            Triple(sourceLibraryId(), access.version().toString(), activation)
        }
        return object : WorkspaceAuthorization {
            override fun <T> withCurrent(action: () -> T): T = withAuthorization(phone) {
                require(sourceLibraryId() == library) { "个人库已变化" }
                require(harnessActivation() == activation) { "任务 Harness 已变化" }
                require(workspaceAccess(settings()).version().toString() == version) {
                    "工作区绑定或授权已变化"
                }
                require(harnessActivation() == activation) { "任务 Harness 已变化" }
                action()
            }
        }
    }

    private fun select(phone: PairedPhone, turn: String, origin: DispatchOrigin, notify: Boolean = false): Selection {
        val activation = harnessActivation()
        val (current, access, library) = withAuthorization(phone) {
            val library = sourceLibraryId()
            require(origin.libraryId == library) { "原消息不属于当前个人库" }
            val current = settings()
            Triple(current, workspaceAccess(current), library)
        }
        val accessVersion = access.version().toString()
        val authority = object : WorkspaceAuthorization {
            override fun <T> withCurrent(action: () -> T): T = withAuthorization(phone) {
                require(origin.libraryId == sourceLibraryId()) { "原消息个人库已变化" }
                require(harnessActivation() == activation) { "任务 Harness 已变化" }
                require(workspaceAccess(settings()).version().toString() == accessVersion) {
                    "工作区绑定或授权已变化，请重新发送这条消息"
                }
                require(harnessActivation() == activation) { "任务 Harness 已变化" }
                action()
            }
        }
        // The factory only builds a binding. It must use authority inside the actual
        // runtime read/Ingress commit; holding this monitor around execute would deadlock.
        val binding = createWorkspaceTools(current, access, PhoneWorkspaceTurn(phone.source, turn, origin, notify, authority))
        // The paired phone speaks the two-tool workspace protocol; the desktop assistant's own card reading stays on the desktop.
        val registry = ToolRegistry(binding.tools.filter { it.spec.name !in CardReadTools.names }, declaration = { it })
        val declarations = JSONArray(registry.specs().map { spec ->
            val tool = spec.name
            require(tool in WorkspaceAssistantProtocol.fields) { "电脑工作区工具协议不兼容" }
            val declaration = spec.toResponsesJson()
            val schema = declaration.getJSONObject("parameters")
            val properties = schema.getJSONObject("properties")
            require(properties.keySet() == WorkspaceAssistantProtocol.fields.getValue(tool)) {
                "工作区工具不能接收原文、来源身份或旧工单字段"
            }
            require(WorkspaceAssistantProtocol.requiredFields(schema.getJSONArray("required")) == WorkspaceAssistantProtocol.required.getValue(spec.name)) {
                "工作区工具声明缺少项目选择"
            }
            if (tool == WorkspaceAssistantProtocol.SEND_REQUEST) {
                val attachments = properties.getJSONObject("attachments")
                require(attachments.optString("type") == "array") { "工作区附件声明必须是数组" }
                val items = attachments.getJSONObject("items")
                require(items.optString("type") == "object" &&
                    items.getJSONObject("properties").keySet() == WorkspaceAssistantProtocol.attachmentFields &&
                    WorkspaceAssistantProtocol.requiredFields(items.getJSONArray("required")) == WorkspaceAssistantProtocol.attachmentRequired) {
                    "工作区附件声明格式无效"
                }
            }
            if (tool == WorkspaceAssistantProtocol.READ_RESULT) {
                val reference = properties.getJSONObject("reference")
                require(reference.optString("type") == "object" &&
                    reference.getJSONObject("properties").keySet() == WorkspaceAssistantProtocol.referenceFields &&
                    WorkspaceAssistantProtocol.requiredFields(reference.getJSONArray("required")) == WorkspaceAssistantProtocol.referenceFields) {
                    "工作区结果引用参数格式无效"
                }
            }
            declaration
        })
        val scope = digest(JSONArray(listOf(WORKSPACE_PROTOCOL, phone.source, turn, access.version(), activation, originJson(origin), declarations)).toString())
        return authority.withCurrent { Selection(scope, authorizationScope(phone, access, library), declarations, registry, authority) }
    }

    private fun original(value: JSONObject): DispatchOrigin {
        require(value.keySet() == setOf("libraryId", "conversationId", "messageId", "at", "attachments")) { "原消息身份字段无效" }
        fun text(key: String) = (value.opt(key) as? String)?.also {
            require(it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl)) { "原消息身份无效" }
        } ?: error("缺少原消息身份：" + key)
        val library = text("libraryId"); val conversation = text("conversationId"); val message = text("messageId")
        require(conversation == ASSISTANT_MAIN_CONVERSATION) { "原消息会话不匹配" }
        require(library == sourceLibraryId()) { "原消息不属于当前个人库" }
        val at = when (val stamp = value.opt("at")) { is Long -> stamp; is Int -> stamp.toLong(); else -> error("原消息时间必须为整数") }
        val attachments = value.optJSONArray("attachments") ?: error("缺少原消息附件清单")
        require(attachments.length() <= OriginAttachment.MAX_FILES) { "消息附件最多四份" }
        return DispatchOrigin(message, at, (0 until attachments.length()).map { OriginAttachment.fromJson(attachments.getJSONObject(it)) }, library, conversation)
    }
    private fun originJson(origin: DispatchOrigin) = JSONObject().put("libraryId", origin.libraryId).put("conversationId", origin.conversationId)
        .put("messageId", origin.messageId).put("at", origin.at).put("attachments", origin.attachmentsJson())
    private fun checkedReceipt(receipt: JSONObject): JSONObject {
        when (receipt.opt("outcome")) {
            "saved" -> require(receipt.keySet() == setOf("outcome", "displayed") && (receipt.opt("displayed") as? String)?.isNotBlank() == true) { "保存回执格式无效" }
            "cleared" -> {
                require(receipt.keySet() == setOf("outcome", "clearedAt")) { "清空回执格式无效" }
                val at = receipt.opt("clearedAt")
                require((at is Long || at is Int) && (at as Number).toLong() > 0) { "清空回执时间无效" }
            }
            else -> error("通知确认需要真实保存或清空回执")
        }
        return JSONObject(receipt.toString())
    }

    fun handle(identity: String, payload: JSONObject, size: Int): JSONObject {
        val response = JSONObject().put("protocol", PROTOCOL)
        val operation = payload.opt("operation")
        val limit = when {
            operation == "api-start" -> MAX_MODEL_BYTES
            operation == "task" && payload.optString("action") == "panel" -> WorkspacePanelRequest.MAX_CARRIER_BYTES
            else -> MAX_REQUEST_BYTES
        }
        if (size > limit) return response.put("error", "手机请求过长")
        return try {
            val phone = authorized(identity, payload) ?: return if (operation == "catalog") response.put("value", JSONObject())
                else response.put("error", "请在电脑的「手机委派授权」中授权这台手机，再重试")
            if (operation in setOf("api-start", "api-read", "api-close")) {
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
                    else -> {
                        require(payload.keySet() == common)
                        apiStreams.cancel(phone.generation,id)
                        JSONObject()
                    }
                }
                return withAuthorization(phone) { response.put("value", value) }
            }
            if (operation == "task") {
                require(payload.keySet() == setOf("protocol","operation","credential","action","args"))
                val action = payload.getString("action")
                if (action == "panel") {
                    val control = taskControl ?: error("电脑未接入工作区控制")
                    val args = payload.getJSONObject("args")
                    val request = WorkspacePanelRequest.parse(args)
                    val authority = taskAuthorization(phone, JSONObject().put("project", request.project)
                        .put("scope", request.authorizationId))
                    val result = control(action, args, authority)
                    return authority.withCurrent { response.put("value", result) }
                }
                if (action in PhoneTaskOperations.desktopRead) {
                    val authority = taskAuthorization(phone)
                    val value = task(phone, action, payload.getJSONObject("args"))
                    return authority.withCurrent { response.put("value", value) }
                }
                if (action in PhoneTaskOperations.desktopControl) {
                    val control = taskControl ?: error("电脑未接入工作区控制")
                    val args = payload.getJSONObject("args")
                    val authority = taskAuthorization(phone, args)
                    authority.withCurrent { Unit }
                    val value = control(action, args, authority)
                    return authority.withCurrent { response.put("value", value) }
                }
                if (action == "answer" && taskControl != null) {
                    val authority = taskAuthorization(phone)
                    val value = taskControl(action, payload.getJSONObject("args"), authority)
                    return authority.withCurrent { response.put("value", value) }
                }
                return withAuthorization(phone) {
                    response.put("value", task(phone, action, payload.getJSONObject("args")))
                }
            }
            if (operation == "notifications") {
                require(payload.keySet() == setOf("protocol", "operation", "credential")) { "通知查询格式无效" }
                val roles = taskModelCatalog()
                return withAuthorization(phone) {
                    response.put("value",pendingNotifications(phone.source)).put("apiModels",apiModelCatalog()).putOpt("taskRoles",roles)
                }
            }
            if (operation == "ack-notification") {
                require(payload.keySet() == setOf("protocol", "operation", "credential", "id") ||
                    payload.keySet() == setOf("protocol", "operation", "credential", "id", "receipt")) { "通知确认格式无效" }
                val id = (payload.opt("id") as? String)?.takeIf(CREDENTIAL::matches) ?: error("通知标识无效")
                val receipt = if (payload.has("receipt")) checkedReceipt(payload.optJSONObject("receipt") ?: error("通知回执应为对象")) else null
                return response.put("value", withAuthorization(phone) { acknowledgeNotification(phone.source, id, receipt) })
            }
            val turn = payload.opt("turn") as? String ?: error("缺少手机话轮标识")
            require(TURN.matches(turn)) { "手机话轮标识无效" }
            when (operation) {
                "catalog" -> {
                    require(payload.opt("protocol") == PROTOCOL && payload.opt("workspaceProtocol") == WORKSPACE_PROTOCOL) { "工作区协议不兼容，请更新配对两端" }
                    require(payload.keySet().all { it in setOf("protocol", "workspaceProtocol", "operation", "turn", "credential", "origin") }) {
                        "手机工作区目录请求含未知字段"
                    }
                    val origin = if (payload.has("origin")) withAuthorization(phone) { original(payload.optJSONObject("origin") ?: error("原消息身份应为对象")) } else null
                    val selected = origin?.let { select(phone, turn, it) }
                    val value = JSONObject().put("workspaceProtocol", WORKSPACE_PROTOCOL).put("workspaceTools", selected?.declarations ?: JSONArray())
                        .put("cardsThroughWorkspace", cardsThroughWorkspace())
                        .put("notifications", true)
                    if (selected != null) value.put("scope", selected.scope)
                    val roles = taskModelCatalog()
                    return withAuthorization(phone) {
                        val currentAccess = workspaceAccess(settings())
                        val currentAuthorization = authorizationScope(phone, currentAccess, sourceLibraryId())
                        selected?.authorization?.withCurrent { }
                        require(selected == null || selected.authorizationScope == currentAuthorization) { "工作区授权已变化，请重新读取目录" }
                        val bound = assistantTools()
                        response.put("value", value.put("apiModels",apiModelCatalog()).putOpt("taskRoles",roles)
                            .put("extensionScope", bound.scope(phone.source, turn)).put("extensions", JSONArray(bound.registry.specs().map { it.toResponsesJson() }))
                            .put("assistantQuestionScope",questionBinding(phone, "")).put("authorizationScope", currentAuthorization))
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
                    require(payload.opt("protocol") == PROTOCOL && payload.opt("workspaceProtocol") == WORKSPACE_PROTOCOL) { "工作区协议不兼容，请更新配对两端" }
                    require(payload.keySet().all { it in setOf("protocol", "workspaceProtocol", "operation", "turn", "scope", "tool", "arguments", "credential", "notify", "origin") }) {
                        "手机工作区调用含未知字段"
                    }
                    val scope = payload.opt("scope") as? String ?: error("缺少工作区绑定版本")
                    val tool = payload.opt("tool") as? String ?: error("缺少工作区工具名称")
                    val arguments = payload.optJSONObject("arguments") ?: error("手机工作区参数应为对象")
                    val notify = payload.opt("notify") ?: false
                    require(notify is Boolean) { "通知选项格式无效" }
                    require(!notify || tool == WorkspaceAssistantProtocol.SEND_REQUEST) { "只读工具不能注册交付通知" }
                    val origin = withAuthorization(phone) { original(payload.optJSONObject("origin") ?: error("缺少宿主原消息身份")) }
                    val selected = select(phone, turn, origin, notify)
                    require(matches(scope, selected.scope)) { "工作区绑定或授权已变化，请重新发送这条消息" }
                    require(tool in selected.registry) { "工作区工具未在当前目录声明" }
                    selected.authorization.withCurrent { }
                    val result = selected.registry.executeWithOutcome(tool, arguments.toString())
                    selected.authorization.withCurrent {
                        require(!result.awaitingNotification || notify && tool == WorkspaceAssistantProtocol.SEND_REQUEST &&
                            result.notificationProject == arguments.opt("project")) { "电脑没有返回本次请求的真实通知登记" }
                        response.put("value", JSONObject().put("workspaceProtocol", WORKSPACE_PROTOCOL).put("text", result.text)
                            .put("status", result.status.name).put("errorCode", result.errorCode)
                            .put("awaitingNotification", result.awaitingNotification).put("notificationProject", result.notificationProject))
                    }
                }
                else -> response.put("error", "未知的手机委派操作")
            }
        } catch (e: com.mindtravel.reduction.runtime.api.NetworkException) {
            response.put("error", e.message?.take(240) ?: "电脑无法连接模型")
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

    /** Read the task store outside the phone grant lock, then recheck the grant before disclosing.
     * Display-only. This directory never authorizes phone model forwarding. */
    private fun taskModelCatalog(): JSONObject? {
        val roles = try { taskRoles() } catch (_: Exception) { null } ?: return null
        val visible = JSONObject()
        val identifier = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,119}(?:/[A-Za-z0-9_.-]{1,100})?")
        for (name in listOf("assistant","worker")) {
            val role = roles.optJSONObject(name) ?: continue
            val provider = (role.opt("provider") as? String)?.takeIf(identifier::matches) ?: continue
            val model = (role.opt("model") as? String)?.takeIf(identifier::matches) ?: continue
            val view = JSONObject().put("provider",provider).put("model",model)
                .put("configured",role.opt("configured")==true).putOpt("revision",role.opt("revision") as? Number)
            role.optJSONObject("capabilities")?.let { view.put("capabilities",ModelCapabilities.publicView(it)) }
            visible.put(name,view)
        }
        return visible
    }

    private fun apiModelCatalog(): JSONObject {
        val result = JSONObject()
        if (apiGateway == null) return result
        val roles = settings().roleModels
        for (role in PairedModelRole.entries) {
            val selected = role.select(roles)
            if (com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver.resolve(selected).canServePaired)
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
        require(com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver.resolve(selected).canServePaired &&
            request.getString("profile") == plugin && request.getString("model") == selected.model()) { "手机与电脑所选角色的 API 模型不匹配" }
        val api = requireNotNull(selected.api())
        // The next model round must retain this grant generation and this exact desktop role configuration.
        val scope = javax.crypto.Mac.getInstance("HmacSHA256").run {
            init(modelScopeKey)
            val inputs = JSONArray(listOf(phone.source,role.wire,plugin,api.toJson()))
            doFinal(inputs.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }
        if (request.has("scope")) require(matches(request.getString("scope"),scope)) { "手机授权或电脑模型已变化，请重新发起对话" }
        val tools = inference.optJSONArray("tools")?.objects().orEmpty().map(ToolSpec::fromDeclaration).map { it.name }
        val previous = inference.getJSONArray("messages").objects().flatMap { message ->
            message.optJSONArray("tool_calls")?.objects().orEmpty().map { it.getJSONObject("function").getString("name") }
        }
        fun checkCurrent() = withAuthorization(phone) {
            val current = role.select(settings().roleModels)
            check(current.plugin == plugin && current.api() == api && !current.missingApi()) { "电脑角色模型配置已变化" }
            val declared = tools + previous
            val permitted = if (role == PairedModelRole.ORCHESTRATOR) declared.all { it in CardReadTools.names } else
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
                            override fun stream(request: com.mindtravel.reduction.runtime.model.ChatRequest,
                                                onEvent: (com.mindtravel.reduction.runtime.api.model.ChatStreamEvent) -> Unit) =
                                gateway.stream(request.copy(diagnostic = context), onEvent)
                        }
                        HarnessProtocol.respond(inference,roles,forwarding,signal,received).toString()
                    }
                } catch (_: com.mindtravel.reduction.runtime.api.NetworkException) {
                    throw com.mindtravel.reduction.runtime.api.NetworkException("电脑无法连接已授权的 API 模型")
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

    companion object {
        const val PROTOCOL = "workspace-control-v1"
        const val WORKSPACE_PROTOCOL = WorkspaceAssistantProtocol.PROTOCOL
        private const val MAX_REQUEST_BYTES = 256 * 1024
        private const val MAX_MODEL_BYTES = 12 * 1024 * 1024
        private val CREDENTIAL = Regex("[0-9a-f]{64}")
        private val TURN = Regex("[A-Za-z0-9._:-]{1,128}")
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
