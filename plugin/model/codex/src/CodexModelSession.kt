package com.mindtravel.reduction.plugin.model.codex

import com.mindtravel.reduction.plugin.model.support.BoundModelSession
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.model.DiscoveredModels
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

class CodexModelSession(
    private val executable: File,
    private val capabilities: ModelCapabilities,
    private val model: String = "default",
    private val progressTimeoutMillis: Long = 120_000L,
    private val discoveryTimeoutMillis: Long = 10_000L,
) : BoundModelSession(ModelBinding(CodexSubscription.PROVIDER, model, "stdio")) {
    private val lifetime = CancelSignal()
    private var server: CodexServer? = null
    private var wire: CodexWire? = null
    private var threadId: String? = null
    private var activeTurnId: String? = null
    private var declaredTools: List<ToolSpec>? = null
    private var handled: List<String> = emptyList()
    private var systemPrompt: String? = null
    private val pending = linkedMapOf<String, Any>()
    private val emittedCalls = linkedMapOf<String, ToolCall>()
    private var lastFinal: String? = null
    private var catalogFile: File? = null
    private var established = false

    private class HistoryRewritten(message: String) : Exception(message)

    override fun negotiate(input: ModelInput): ModelPlan {
        lifetime.ensureActive()
        validate(input)
        capabilities.check(input)
        return ModelPlan(when (input.requirement) {
            ToolRequirement.REQUIRED -> ToolEnforcement.HOST_VALIDATED
            ToolRequirement.NONE -> ToolEnforcement.NONE
            ToolRequirement.AUTO -> ToolEnforcement.AUTO
        })
    }

    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) = invocation(input) {
        negotiate(input)
        val tools = if (input.requirement == ToolRequirement.NONE) emptyList() else input.tools
        val signature = toolSignature(tools)
        val previous = declaredTools
        if (previous == null) declaredTools = tools
        else if (toolSignature(previous) != signature) {
            throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "同一会话的工具声明发生改变")
        }
        val cancellationHook = input.cancellation.onCancel { server?.abort() }
        val requested = System.nanoTime()
        val notice = { kind: String, message: String ->
            input.diagnostic?.event("model.transport_notice", JSONObject().put("kind", kind)
                .put("message", message.take(300))
                .put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requested)))
            Unit
        }
        try {
            val action = if (threadId == null || server?.process?.isAlive != true) {
                if (threadId != null) stopConnection()
                if (established) reportRebuild(input, "connection_closed")
                startFresh(input, tools, notice)
            } else try {
                continueConversation(input, tools, notice)
            } catch (rewritten: HistoryRewritten) {
                stopConnection()
                reportRebuild(input, "history_changed")
                startFresh(input, tools, notice)
            }
            val allowed = if (input.requirement == ToolRequirement.NONE) emptySet() else tools.map { it.name }.toSet()
            when (action) {
                is CodexWire.Action.ToolCall -> {
                    if (action.tool !in allowed) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型调用了未声明的工具")
                    val call = ToolCall(action.callId, action.tool, action.arguments.ifBlank { "{}" })
                    check(emittedCalls.put(call.id, call) == null) { "模型复用工具调用身份" }
                    pending[call.id] = action.requestId
                    emit(ChatStreamEvent.ToolCallDelta(0, call.id, call.name, call.arguments))
                    emit(ChatStreamEvent.Finished("tool_calls"))
                    emit(ChatStreamEvent.Done)
                }
                is CodexWire.Action.Answer -> {
                    if (pending.isNotEmpty()) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型在工具回执前结束")
                    activeTurnId = null
                    lastFinal = action.text
                    if (input.requirement == ToolRequirement.REQUIRED)
                        throw ModelFailure(ModelFailureKind.MISSING_REQUIRED_TOOL, "模型返回中缺少必需工具调用")
                    if (action.text.isBlank()) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型未返回内容")
                    emit(ChatStreamEvent.Content(action.text))
                    emit(ChatStreamEvent.Finished("stop"))
                    emit(ChatStreamEvent.Done)
                }
            }
        } catch (failure: CancellationException) {
            try { stopConnection() } catch (cleanup: Throwable) { throw cleanup }
            throw failure
        } catch (failure: ModelFailure) {
            if (failure.kind in setOf(ModelFailureKind.PROVIDER_FAILURE, ModelFailureKind.INVALID_OUTPUT,
                    ModelFailureKind.INCOMPLETE)) {
                try { stopConnection() } catch (cleanup: Throwable) { throw cleanup }
            }
            throw failure
        } catch (failure: Exception) {
            lifetime.ensureActive()
            input.cancellation.ensureActive()
            // The message for the person stays general; the kind of failure is kept where a developer can find it.
            System.err.println("Codex subscription request failed: " + failure.javaClass.name)
            try { stopConnection() } catch (cleanup: Throwable) { throw cleanup }
            throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 订阅请求未完成，请检查 ChatGPT 登录、工具隔离和可用额度")
        } finally {
            cancellationHook.close()
        }
    }

    private fun reportRebuild(input: ModelInput, reason: String) {
        input.diagnostic?.event("model.session_rebuilt",
            JSONObject().put("reason", reason).put("messages", input.messages.size))
    }

    private fun startFresh(input: ModelInput, tools: List<ToolSpec>,
                           notice: (String, String) -> Unit): CodexWire.Action {
        val system = input.messages.filter { it.role == Role.SYSTEM }
        val prompt = system.joinToString("\n\n") { it.content.orEmpty() }.ifBlank { "Respond to the supplied messages." }
        systemPrompt = prompt
        val history = input.messages.filter { it.role != Role.SYSTEM }
        val last = history.lastOrNull()
            ?: throw ModelFailure(ModelFailureKind.INVALID_INPUT, "Codex 会话需要用户消息")
        if (last.role != Role.USER)
            throw ModelFailure(ModelFailureKind.INVALID_INPUT, "Codex 会话需要以用户消息开始")
        connect(prompt, tools)
        established = true
        val current = requireNotNull(wire)
        val tid = requireNotNull(threadId)
        val seen = linkedSetOf<String>()
        last.images.forEach { seen += imageDigest(it) }
        current.injectItems(tid, historyItems(history.dropLast(1), seen))
        val turn = current.startTurn(tid, turnInput(listOf(last), linkedSetOf()))
        activeTurnId = turn
        handled = input.messages.map(::digest)
        val allowed = if (input.requirement == ToolRequirement.NONE) emptySet() else tools.map { it.name }.toSet()
        return current.awaitTurnAction(tid, turn, allowed, notice)
    }

    private fun continueConversation(input: ModelInput, tools: List<ToolSpec>,
                                     notice: (String, String) -> Unit): CodexWire.Action {
        if (input.messages.size < handled.size) throw HistoryRewritten("会话历史缺少已处理内容")
        for (index in handled.indices) {
            if (digest(input.messages[index]) != handled[index])
                throw HistoryRewritten("会话历史已被改写")
        }
        val added = input.messages.drop(handled.size)
        if (added.isEmpty()) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "模型请求没有新增输入")
        val current = requireNotNull(wire)
        val tid = requireNotNull(threadId)
        val users = mutableListOf<ChatMessage>()
        val requestImages = linkedSetOf<String>()
        var responded = false
        for (message in added) {
            when (message.role) {
                Role.SYSTEM -> throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "系统提示在会话中改变")
                Role.USER -> {
                    if (activeTurnId != null)
                        throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "工具调用未完成前不能开始新的用户轮次")
                    users += message
                }
                Role.ASSISTANT -> {
                    val calls = message.toolCalls
                    val toolMatch = calls.isNotEmpty() && calls.all { call ->
                        val known = emittedCalls[call.id]
                        known != null && known.name == call.name && known.arguments == call.arguments
                    }
                    val contentMatch = calls.isEmpty() && message.content != null && message.content == lastFinal
                    if (!toolMatch && !contentMatch)
                        throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "模型输出历史与当前会话不一致")
                }
                Role.TOOL -> {
                    respondTool(message, current, requestImages)
                    responded = true
                }
            }
        }
        if (users.isNotEmpty()) {
            if (pending.isNotEmpty()) throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "仍有未结束的工具调用")
            current.verifyAccount()
            val turn = current.startTurn(tid, turnInput(users, requestImages))
            activeTurnId = turn
            responded = false
        }
        val turn = activeTurnId ?: throw ModelFailure(ModelFailureKind.INVALID_INPUT, "没有可继续的用户轮次")
        if (!responded && users.isEmpty()) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "模型请求没有新的输入")
        handled = input.messages.map(::digest)
        val allowed = if (input.requirement == ToolRequirement.NONE) emptySet() else tools.map { it.name }.toSet()
        return current.awaitTurnAction(tid, turn, allowed, notice)
    }

    private fun respondTool(message: ChatMessage, current: CodexWire, seen: MutableSet<String>) {
        val callId = message.toolCallId
            ?: throw ModelFailure(ModelFailureKind.INVALID_INPUT, "工具回执缺少调用身份")
        val requestId = pending.remove(callId)
            ?: throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "工具回执不属于当前会话")
        val items = JSONArray()
        val content = message.content.orEmpty()
        if (content.isNotEmpty() || message.images.isEmpty())
            items.put(JSONObject().put("type", "inputText").put("text", content))
        for (image in message.images) addImage(items, seen, image, "inputImage", "imageUrl", "inputText")
        current.respondTool(requestId, true, items)
    }

    private fun connect(baseInstructions: String, tools: List<ToolSpec>) {
        if (wire != null) return
        val catalog = CodexModelCatalog.write(model, capabilities)
        catalogFile = catalog
        // A long-lived session may relaunch after Codex updated itself; follow the new install.
        val program = CodexLocator.resolve(executable.path) ?: executable
        val started = CodexServer.start(program, lifetime, progressTimeoutMillis, model)
        server = started
        val connection = CodexWire({ started.readLine() }, started::write)
        wire = connection
        try {
            val identity = connection.initialize()
            CodexVersion.require(identity.version, program)
            if (identity.status != CodexSubscription.Status.Ready) {
                throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE,
                    if (identity.status == CodexSubscription.Status.WrongAuth) "请使用 ChatGPT 登录，不能用 API 密钥代替订阅"
                    else "Codex 登录不可用，请先在电脑上登录 ChatGPT")
            }
            val thread = isolatedThread(connection, catalog, baseInstructions, tools)
            threadId = thread
            CodexProcesses.thread(started.process.pid(), thread)
        } catch (failure: Throwable) {
            try { stopConnection() } catch (cleanup: Throwable) { throw cleanup }
            throw failure
        }
    }

    private fun dynamicTools(tools: List<ToolSpec>): JSONArray = JSONArray(tools.map { spec ->
        val declaration = spec.toResponsesJson()
        JSONObject().put("type", "function").put("name", spec.name)
            .put("description", spec.description)
            .put("inputSchema", declaration.optJSONObject("parameters")
                ?: JSONObject().put("type", "object").put("properties", JSONObject()))
    })

    private fun historyItems(messages: List<ChatMessage>, seen: MutableSet<String>): JSONArray {
        val items = JSONArray()
        for (message in messages) when (message.role) {
            Role.SYSTEM -> Unit
            Role.USER -> {
                val content = JSONArray()
                message.content?.takeIf(String::isNotEmpty)?.let { content.put(textItem("input_text", it)) }
                for (image in message.images) addImage(content, seen, image, "input_image", "image_url", "input_text")
                items.put(JSONObject().put("type", "message").put("role", "user").put("content", content))
            }
            Role.ASSISTANT -> {
                val text = message.content
                if (!text.isNullOrEmpty()) items.put(JSONObject().put("type", "message")
                    .put("role", "assistant").put("content",
                        JSONArray().put(textItem("output_text", text))))
                for (call in message.toolCalls) items.put(JSONObject().put("type", "function_call")
                    .put("call_id", call.id).put("name", call.name).put("arguments", call.arguments))
            }
            Role.TOOL -> {
                val output: Any = if (message.images.isEmpty()) message.content.orEmpty() else {
                    val content = JSONArray()
                    message.content?.takeIf(String::isNotEmpty)?.let { content.put(textItem("input_text", it)) }
                    for (image in message.images) addImage(content, seen, image, "input_image", "image_url", "input_text")
                    content
                }
                items.put(JSONObject().put("type", "function_call_output")
                    .put("call_id", message.toolCallId.orEmpty()).put("output", output))
            }
        }
        return items
    }

    private fun imageDigest(image: ChatImage): String = image.mediaType + "\u0000" + image.base64

    private fun addImage(content: JSONArray, seen: MutableSet<String>, image: ChatImage,
                         type: String, field: String, textType: String) {
        if (seen.add(imageDigest(image))) {
            content.put(JSONObject().put("type", type).put(field, "data:${image.mediaType};base64,${image.base64}"))
        } else {
            content.put(textItem(textType, "［同一张图片已在本轮消息中发送：${image.name}］"))
        }
    }

    private fun textItem(type: String, text: String) = JSONObject().put("type", type).put("text", text)

    private fun turnInput(messages: List<ChatMessage>, seen: MutableSet<String>): JSONArray {
        val input = JSONArray()
        for (message in messages) {
            message.content?.takeIf(String::isNotEmpty)?.let {
                input.put(JSONObject().put("type", "text").put("text", it))
            }
            for (image in message.images) addImage(input, seen, image, "image", "url", "text")
        }
        return input
    }

    private fun toolSignature(tools: List<ToolSpec>): String =
        tools.joinToString("\u0000") { it.name + ":" + it.toResponsesJson().toString() }

    private fun digest(message: ChatMessage): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(message.toJson().toString().toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun stopConnection() {
        val current = server
        if (current == null) {
            catalogFile?.delete()
            catalogFile = null
            return
        }
        current.shutdown()
        server = null
        wire = null
        threadId = null
        activeTurnId = null
        declaredTools = null
        handled = emptyList()
        systemPrompt = null
        lastFinal = null
        pending.clear()
        emittedCalls.clear()
        catalogFile?.delete()
        catalogFile = null
    }

    /** Discovery opens one short-lived process, reads login and model list, and reaps it with evidence. */
    fun discover(signal: CancelSignal): DiscoveredModels {
        lifetime.ensureActive()
        signal.ensureActive()
        val started = CodexServer.start(executable, signal, discoveryTimeoutMillis, model)
        val connection = CodexWire({ started.readLine() }, started::write)
        try {
            return connection.discover { version -> CodexVersion.require(version, executable) }
        } finally {
            started.shutdown()
        }
    }

    /** Reads plan and usage in one short-lived process; no thread or turn is started. */
    fun account(signal: CancelSignal): com.mindtravel.reduction.runtime.model.ModelAccount? {
        lifetime.ensureActive()
        signal.ensureActive()
        val started = CodexServer.start(executable, signal, discoveryTimeoutMillis, model)
        try {
            val connection = CodexWire({ started.readLine() }, started::write)
            if (connection.initialize().status != CodexSubscription.Status.Ready) return null
            return connection.account()
        } finally {
            started.shutdown()
        }
    }

    /** Opt-in preflight: two separate processes must produce two distinct read-only threads, no turn submitted. */
    fun probeThread(signal: CancelSignal): String {
        lifetime.ensureActive()
        signal.ensureActive()
        val catalog = CodexModelCatalog.write(model, capabilities)
        val started = CodexServer.start(executable, signal, discoveryTimeoutMillis, model)
        try {
            val connection = CodexWire({ started.readLine() }, started::write)
            val identity = connection.initialize()
            CodexVersion.require(identity.version, executable)
            check(identity.status == CodexSubscription.Status.Ready) { "Codex ChatGPT login is not ready" }
            return isolatedThread(connection, catalog, "Respond to the supplied messages.", emptyList())
        } finally {
            try { started.shutdown() } finally { catalog.delete() }
        }
    }

    private fun isolatedThread(connection: CodexWire, catalog: File, baseInstructions: String,
                               tools: List<ToolSpec>): String {
        val config = connection.configuration()
        val isolation = CodexIsolation.plan(config, connection.features(), catalog.absolutePath)
        val thread = connection.prepareThread(model, baseInstructions, dynamicTools(tools), isolation.config)
        connection.verifyFeatures(thread, isolation.disabledFeatures)
        return thread
    }

    override fun release() {
        lifetime.cancel()
        stopConnection()
    }
}

internal fun confirmExit(process: Process) {
    if (!process.waitFor(3, TimeUnit.SECONDS)) throw ModelFailure(ModelFailureKind.CLEANUP_FAILED, "无法确认订阅进程已退出")
}
