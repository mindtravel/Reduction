package com.mindtravel.reduction.plugin.harness.superagent.runtime.session

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** A short description of one screenshot, generated in the background with the role model. */
object PictureSummary {
    const val LIMIT = 120
    const val INSTRUCTION = "用一两句话概括这张截图里看得见的内容：哪个程序、哪个窗口或会话、关键文字（人名、最新几条消息的发送者和大意、按钮和输入框状态），不超过120字。"

    fun pictureHash(image: ChatImage): String =
        MessageDigest.getInstance("SHA-256").digest(image.base64.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun stateName(hash: String) = "picture-summary:$hash"

    fun limit(text: String, max: Int = LIMIT): String {
        val clean = text.trim().replace(Regex("\\s+"), " ")
        if (clean.codePointCount(0, clean.length) <= max) return clean
        return clean.substring(0, clean.offsetByCodePoints(0, max)).trimEnd()
    }

    fun request(image: ChatImage, cancellation: CancelSignal = CancelSignal()): ModelInput = ModelInput(
        messages = listOf(ChatMessage(Role.USER, INSTRUCTION, images = listOf(image))),
        tools = emptyList(),
        requirement = ToolRequirement.NONE,
        cancellation = cancellation,
        diagnosticRequestId = "picture-summary:" + pictureHash(image)
    )

    fun summarize(session: ModelSession, image: ChatImage, cancellation: CancelSignal = CancelSignal(),
                  limit: Int = LIMIT): String {
        val input = request(image, cancellation)
        session.negotiate(input)
        val text = StringBuilder()
        var done = false
        var reason: String? = null
        session.stream(input) { event ->
            cancellation.ensureActive()
            when (event) {
                is ChatStreamEvent.Content -> text.append(event.text)
                is ChatStreamEvent.ToolCallDelta -> throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "概括请求不应返回工具调用")
                is ChatStreamEvent.Failure -> throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, event.message)
                is ChatStreamEvent.Finished -> reason = event.reason
                ChatStreamEvent.Done -> done = true
            }
        }
        cancellation.ensureActive()
        if (!done || reason !in setOf("stop", "length")) throw ModelFailure(ModelFailureKind.INCOMPLETE, "概括响应未完整结束")
        val result = limit(text.toString(), limit)
        if (result.isBlank()) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "概括为空")
        return result
    }
}

/**
 * Generates summaries once per picture content hash, one at a time in the background, and stores
 * each result in session_state so it survives a restart. A request never waits for a summary.
 */
class PictureSummaries(
    private val sessionId: String,
    private val inbox: SessionInbox,
    private val model: () -> ModelSession?,
    private val observe: (String, JSONObject) -> Unit = { _, _ -> },
    private val executor: Executor,
    private val cancellation: CancelSignal = CancelSignal(),
    private val limit: Int = PictureSummary.LIMIT
) {
    private val attempted = ConcurrentHashMap.newKeySet<String>()
    private val cache = ConcurrentHashMap<String, String>()
    private val hashes = java.util.IdentityHashMap<ChatImage, String>()
    private val queue = ConcurrentLinkedQueue<Pair<String, ChatImage>>()
    private val draining = AtomicBoolean(false)

    private fun hashOf(image: ChatImage): String = synchronized(hashes) {
        hashes.getOrPut(image) { PictureSummary.pictureHash(image) }
    }

    fun schedule(messages: List<ChatMessage>) {
        var added = false
        for (message in messages) for (image in message.images) {
            val hash = hashOf(image)
            if (attempted.add(hash)) { queue += hash to image; added = true }
        }
        if (added) submit()
    }

    fun summary(image: ChatImage): String? {
        val hash = hashOf(image)
        cache[hash]?.let { return it }
        return stored(hash)?.also { cache[hash] = it }
    }

    private fun stored(hash: String): String? {
        val raw = inbox.state(sessionId, PictureSummary.stateName(hash)) ?: return null
        return runCatching { JSONObject(raw).optString("summary") }.getOrNull()?.takeIf(String::isNotBlank)
    }

    private fun submit() {
        if (!draining.compareAndSet(false, true)) return
        try { executor.execute(::drain) } catch (failure: Throwable) {
            draining.set(false)
            if (queue.isNotEmpty()) queue.clear()
        }
    }

    private fun drain() {
        try {
            while (true) {
                cancellation.ensureActive()
                val next = queue.poll() ?: break
                run(next.first, next.second)
            }
        } catch (_: CancellationException) {
            queue.clear()
        } finally {
            draining.set(false)
            if (!cancellation.isCancelled && queue.isNotEmpty()) submit()
        }
    }

    private fun run(hash: String, image: ChatImage) {
        try {
            cancellation.ensureActive()
            cache[hash]?.let { return }
            stored(hash)?.let { cache[hash] = it; return }
            val session = model() ?: return
            val summary = try {
                session.use { PictureSummary.summarize(it, image, cancellation, limit) }
            } catch (failure: Throwable) {
                if (failure is CancellationException) return
                diagnostic(hash, failure)
                return
            }
            cancellation.ensureActive()
            inbox.saveState(sessionId, PictureSummary.stateName(hash), JSONObject().put("summary", summary).toString())
            cache[hash] = summary
        } catch (failure: Throwable) {
            if (failure !is CancellationException) diagnostic(hash, failure)
        }
    }

    private fun diagnostic(hash: String, failure: Throwable) {
        runCatching {
            observe("picture.summary_failed", JSONObject().put("hash", hash)
                .put("message", (failure.message ?: failure.javaClass.simpleName).take(200)))
        }
    }
}
