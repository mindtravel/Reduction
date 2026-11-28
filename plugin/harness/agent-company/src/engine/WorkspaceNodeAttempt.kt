package com.mindtravel.reduction.harness.node

import com.mindtravel.reduction.feature.chat.model.ChatCallbacks
import com.mindtravel.reduction.feature.chat.model.ChatSession
import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import com.mindtravel.reduction.model.chat.ChatGateway
import com.mindtravel.reduction.model.chat.ChatMessage
import com.mindtravel.reduction.model.chat.ChatRequest
import com.mindtravel.reduction.model.chat.ChatStreamEvent
import com.mindtravel.reduction.model.chat.Role
import com.mindtravel.reduction.model.chat.ToolRoundBudget
import com.mindtravel.reduction.model.chat.ToolLifetime

/** One execution attempt of one workspace node, including material-page continuations. */
class WorkspaceNodeAttempt : AutoCloseable {
    val toolRounds = ToolRoundBudget()
    private val lifetime = ToolLifetime.Run()
    private val replies = WorkspaceNodeReplies()
    private val earlierEvidence = mutableListOf<ChatMessage>()
    private var lastRequest: ChatRequest? = null
    private var readResponse: ((ChatRequest) -> List<ChatStreamEvent>)? = null
    private val model = object : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            lastRequest = request
            checkNotNull(readResponse)(request).forEach(onEvent)
        }
    }

    fun runPage(
        request: ChatRequest,
        tools: ToolRegistry,
        canRead: Boolean,
        checkActive: () -> Unit,
        stalled: () -> Boolean,
        readResponse: (ChatRequest) -> List<ChatStreamEvent>
    ): StaffResult {
        checkActive()
        lastRequest = request
        this.readResponse = readResponse
        var result = StaffResult("", "failed", "Staff 未返回有效结果")
        var ordinaryReply: String? = null
        ChatSession(model, networkAttempts = 1, toolRoundBudget = toolRounds).run(request.copy(toolLifetime = lifetime), tools, object : ChatCallbacks {
            override fun onToken(text: String) {}
            override fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean) {}
            override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String) {}
            override fun onCompleted(text: String) { ordinaryReply = text }
            override fun yieldAfterTools() = stalled()
            override fun onToolLimit(message: String, finalRequest: ChatRequest) {
                result = finishWorkspaceNode(model, withEarlierEvidence(finalRequest), message)
            }
            override fun onFailed(message: String) { result = StaffResult("", "failed", message) }
        })
        checkActive()
        if (stalled()) return StaffResult(result.text, "no_progress", "相同工具和参数连续三次返回相同失败")
        val text = ordinaryReply ?: return result
        require(text.isNotBlank() && text.length <= 64000) { "Staff 未返回有效结果" }
        val answered = checkNotNull(lastRequest)
        result = replies.accept(model, answered, text, canRead)
        checkActive()
        if (result.pageRequest != null && answered.messages.size > request.messages.size) {
            // Keep tool calls, their receipts and attached media, without copying every material page.
            if (earlierEvidence.isEmpty()) earlierEvidence += request.messages.dropWhile { it.role == Role.SYSTEM }
            earlierEvidence += answered.messages.drop(request.messages.size)
        }
        return result
    }

    private fun withEarlierEvidence(request: ChatRequest): ChatRequest {
        if (earlierEvidence.isEmpty()) return request
        val system = request.messages.takeWhile { it.role == Role.SYSTEM }
        return request.copy(messages = system + earlierEvidence + request.messages.drop(system.size))
    }

    override fun close() = lifetime.close()
}
