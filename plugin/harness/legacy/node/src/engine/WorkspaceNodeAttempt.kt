package com.mindtravel.reduction.plugin.harness.legacy.node.engine

import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessHooks

import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolBatchControl
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.chat.model.ToolLifetime
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** The Chief can guide this same model history or explicitly yield the node. */
data class NodeReview(val instruction: String? = null, val pauseReason: String? = null)

/** One execution attempt of one workspace node, including material-page continuations. */
class WorkspaceNodeAttempt : AutoCloseable {
    private val lifetime = ToolLifetime.Run()
    private val replies = WorkspaceNodeReplies()
    private val inPage = AtomicBoolean()
    private val earlierEvidence = mutableListOf<ChatMessage>()
    private val earlierSources = mutableListOf<JSONObject>()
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
        tools: HarnessTools,
        canRead: Boolean,
        checkActive: () -> Unit,
        reviewProgress: () -> NodeReview,
        readResponse: (ChatRequest) -> List<ChatStreamEvent>
    ): StaffResult {
        check(inPage.compareAndSet(false, true)) { "A node attempt cannot run concurrent pages" }
        return try {
            runPageBound(request, tools, canRead, checkActive, reviewProgress, readResponse)
        } finally { inPage.set(false) }
    }

    private fun runPageBound(
        request: ChatRequest,
        tools: HarnessTools,
        canRead: Boolean,
        checkActive: () -> Unit,
        reviewProgress: () -> NodeReview,
        readResponse: (ChatRequest) -> List<ChatStreamEvent>
    ): StaffResult {
        checkActive()
        val pageInput = withEarlierEvidence(request).copy(toolLifetime = lifetime)
        lastRequest = pageInput
        this.readResponse = readResponse
        var result = StaffResult("", "failed", "Staff 未返回有效结果")
        var ordinaryReply: String? = null
        val callbacks = object : ChatCallbacks {
            override fun beforeModelRequest() = checkActive()
            override fun beforeToolExecution(): Boolean { checkActive(); return true }
            override fun onToken(text: String) {}
            override fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean) {}
            override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String) {}
            override fun onCompleted(text: String) { ordinaryReply = text }
            override fun afterToolBatch(): ToolBatchControl {
                checkActive()
                val review = reviewProgress()
                checkActive()
                review.pauseReason?.let {
                    result = StaffResult("", "chief_paused", it)
                    return ToolBatchControl(shouldYield = true)
                }
                return ToolBatchControl(instruction = review.instruction)
            }
            override fun onFailed(message: String) { result = StaffResult("", "failed", message) }
        }
        ChatSession(model, networkAttempts = 1).runWithTools(pageInput, tools, callbacks)
        checkActive()
        val text = ordinaryReply ?: return result
        require(text.isNotBlank() && text.length <= 64000) { "Staff 未返回有效结果" }
        val answered = checkNotNull(lastRequest)
        val clarification = replies.accept(model, answered, text, canRead, tools, object : HarnessHooks {
            override fun beforeModelRequest() = checkActive()
            override fun beforeToolExecution(): Boolean { checkActive(); return true }
            override fun afterToolBatch() = callbacks.afterToolBatch()
        })
        if (result.stopReason != "chief_paused") result = clarification
        checkActive()
        if (result.pageRequest != null) rememberPage(request, pageInput, answered)
        return result
    }

    private fun rememberPage(original: ChatRequest, pageInput: ChatRequest, answered: ChatRequest) {
        fun retainSources(request: ChatRequest, from: Int, offset: Int) {
            for (i in 0 until request.diagnosticSources.length()) {
                val source = request.diagnosticSources.getJSONObject(i)
                val index = source.getInt("messageIndex")
                if (index >= from) earlierSources += JSONObject(source.toString()).put("messageIndex", offset + index - from)
            }
        }
        if (earlierEvidence.isEmpty()) {
            val systemCount = original.messages.takeWhile { it.role == Role.SYSTEM }.size
            earlierEvidence += original.messages.drop(systemCount)
            retainSources(original, systemCount, 0)
        }
        val offset = earlierEvidence.size
        earlierEvidence += answered.messages.drop(pageInput.messages.size)
        retainSources(answered, pageInput.messages.size, offset)
    }

    private fun withEarlierEvidence(request: ChatRequest): ChatRequest {
        if (earlierEvidence.isEmpty()) return request
        val system = request.messages.takeWhile { it.role == Role.SYSTEM }
        val sources = mutableListOf<JSONObject>()
        for (i in 0 until request.diagnosticSources.length()) {
            val source = JSONObject(request.diagnosticSources.getJSONObject(i).toString())
            if (source.getInt("messageIndex") >= system.size)
                source.put("messageIndex", source.getInt("messageIndex") + earlierEvidence.size)
            sources += source
        }
        sources += earlierSources.map { JSONObject(it.toString()).put("messageIndex", it.getInt("messageIndex") + system.size) }
        return request.copy(messages = system + earlierEvidence + request.messages.drop(system.size),
            diagnosticSources = JSONArray(sources.sortedBy { it.getInt("messageIndex") }))
    }

    override fun close() = lifetime.close()
}
