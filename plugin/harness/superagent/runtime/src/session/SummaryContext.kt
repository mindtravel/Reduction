package com.mindtravel.reduction.plugin.harness.superagent.runtime.session

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** One summary card the person can read and edit. Its [id] stays the same while the card is updated. */
data class SummaryCard(val id: String, val text: String)

/**
 * User-visible card storage for conversation summaries. The host implements it on the normal
 * card write path, including its scope and version checks.
 *
 * [read] returns the text the person currently sees, with their edits, or null when the card was
 * deleted. [write] creates a card at [path] when [cardId] is null or no longer exists, otherwise
 * updates that same card.
 */
interface SummaryCardStore {
    fun read(cardId: String?, path: String): SummaryCard?
    fun write(cardId: String?, path: String, text: String): SummaryCard
}

/** Runs the summary model away from the turn thread. Throws when the model fails or is cancelled. */
fun interface SummaryModel {
    fun summarize(messages: List<ChatMessage>, cancellation: CancelSignal): String
}

/** The fixed text and limits of the conversation summary. The instruction is deliberately code, not a prompt resource. */
object ConversationSummary {
    const val FOLDER = "助手记忆"
    const val PREFACE = "［更早对话的摘要，不是用户新说的话］"
    /**
     * 2000 characters is roughly 1–2k tokens (about 3–6 KB of UTF-8) against a 600 KB / ~150k
     * token request budget, so it stays tiny while still holding dozens of durable facts and
     * remaining readable in one card screen. Longer model output is cut at this hard limit.
     */
    const val MAX_CHARS = 2000

    const val INSTRUCTION = """你是对话摘要整理助手。请把「已有的摘要」和「新切掉的对话」合并成一份新的摘要，供助手在后续对话中记住之前的事。
只保留下面这些内容：
- 用户是谁，以及希望怎么称呼自己、怎么称呼助手
- 用户明确说过的偏好、要求和纠正
- 已经定下的决定
- 正在进行和未完成的事，以及能认出它们的标识（工单号、卡片名、文件路径等）
- 用户明确要求记住的事实
不要写：寒暄和客套、工具返回的原始内容、已经结束且没有后续的过程、你的猜测。
不要编造对话中没有出现的信息；不确定时不要写。
只输出摘要正文，不要加标题或解释。总长度不超过 2000 字。"""

    fun cardPath(info: SessionInfo): String {
        val raw = if (info.role == SessionRole.orchestrator) "主对话" else info.title
        val cleaned = raw.map { if (it == '/' || it == '\\' || it.isISOControl()) ' ' else it }
            .joinToString("").trim().take(40)
        val label = cleaned.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "会话"
        val tag = info.id.takeLast(6).ifBlank { "session" }
        return "$FOLDER/$label·$tag"
    }

    fun userPrompt(previous: String?, transcript: String): String =
        "已有的摘要：\n${previous?.trim()?.takeIf(String::isNotEmpty) ?: "（还没有）"}\n\n新切掉的对话：\n$transcript"
}

/**
 * Keeps a rolling summary of the part of the history that is about to be cut away.
 *
 * Before the sent part reaches the high mark, the summary model folds the turns that will be
 * dropped (and the previous summary) into one candidate off the turn thread. At the cut the
 * candidate is written to the session's card and the kept history starts at the summarized
 * boundary, so every request between two cuts has the same beginning. A slow, failed or
 * unavailable model never delays a request: the cut falls back to the plain recent-turns window.
 */
class SummarySessionContext(
    private val info: SessionInfo,
    private val summarizer: SummaryModel,
    private val cards: SummaryCardStore,
    private val window: RecentTurns = RecentTurns(),
    private val loadState: () -> String? = { null },
    private val saveState: (String) -> Unit = {},
    private val observe: (String, JSONObject) -> Unit = { _, _ -> },
    executor: Executor? = null,
    private val timeoutMs: Long = SUMMARY_TIMEOUT_MS,
    private val prepareAtFraction: Double = PREPARE_AT_FRACTION,
    private val minExtensionBytes: Long? = null
) : SessionContext, AutoCloseable {
    private val path = ConversationSummary.cardPath(info)
    private val lock = Any()
    private val ownedExecutor: ExecutorService? = if (executor == null)
        Executors.newSingleThreadExecutor { task -> Thread(task, "superagent-summary-$info.id").apply { isDaemon = true } }
    else null
    private val worker: Executor = executor ?: ownedExecutor!!
    private var restored = false
    private var loadedStart = 0
    private var cardId: String? = null
    private var ready: Ready? = null
    private var running: Job? = null
    private var failed = false
    private var nextToken = 0

    private class Ready(val coveredEnd: Int, val text: String, val baseText: String?)
    private class Job(
        val token: Int, val from: Int, val to: Int, val history: List<ChatMessage>,
        val previousText: String?, val baseText: String?, val signal: CancelSignal
    ) {
        @Volatile var timedOut = false
        var timer: ScheduledFuture<*>? = null
    }

    init {
        val raw = runCatching(loadState).getOrNull()
        if (raw != null) runCatching {
            val state = JSONObject(raw)
            loadedStart = state.optInt("start", 0).coerceAtLeast(0)
            cardId = state.optString("cardId").takeIf { it.isNotBlank() }
        }
    }

    override fun start(history: List<ChatMessage>): Int = synchronized(lock) {
        restoreLocked(history)
        val current = window.currentStart()
        val high = window.highBudget()
        if (window.remaining(history) <= high) return current
        val pending = ready
        if (pending != null && !failed && pending.coveredEnd > current && pending.coveredEnd <= history.size) {
            val sentBytes = RecentTurns.bytesBetween(history, pending.coveredEnd, history.size)
            val lookup = runCatching { cards.read(cardId, path) }
            if (lookup.isFailure) {
                observe("context.summary.card_failed", JSONObject().put("action", "read")
                    .put("message", lookup.exceptionOrNull()?.message.orEmpty().take(500)))
            } else {
                val visible = lookup.getOrNull()
                val baseMatches = visible?.text?.trim().orEmpty() == pending.baseText?.trim().orEmpty()
                if (sentBytes <= high && baseMatches) {
                    val stored = runCatching { cards.write(cardId, path, pending.text) }
                    if (stored.isSuccess) {
                        val card = stored.getOrThrow()
                        cancelRunningLocked()
                        cardId = card.id
                        window.cutTo(pending.coveredEnd)
                        saveStateLocked()
                        observe("context.summary.applied", JSONObject().put("from", current)
                            .put("to", pending.coveredEnd).put("cardId", card.id))
                        return pending.coveredEnd
                    }
                    observe("context.summary.card_failed", JSONObject().put("action", "write").put("message",
                        stored.exceptionOrNull()?.message.orEmpty().take(500)))
                } else {
                    observe("context.summary.discarded", JSONObject().put("reason",
                        if (!baseMatches) "card_changed" else "budget").put("covered", pending.coveredEnd)
                        .put("sentBytes", sentBytes))
                }
            }
        }
        val boundary = window.cutBoundary(history)
        cancelRunningLocked()
        window.cutTo(boundary)
        saveStateLocked()
        if (pending != null) observe("context.summary.skipped", JSONObject().put("from", current).put("to", boundary))
        boundary
    }

    override fun prepare(history: List<ChatMessage>) = synchronized(lock) {
        restoreLocked(history)
        if (failed || running != null) return
        val current = window.currentStart()
        val high = window.highBudget()
        val low = window.lowBudget()
        val remaining = window.remaining(history)
        if (remaining <= low || remaining < (high * prepareAtFraction).toLong()) return
        val boundary = window.cutBoundary(history)
        if (boundary <= current || boundary > history.size) return
        val lookup = runCatching { cards.read(cardId, path) }
        if (lookup.isFailure) {
            observe("context.summary.card_failed", JSONObject().put("action", "read")
                .put("message", lookup.exceptionOrNull()?.message.orEmpty().take(500)))
            return
        }
        val card = lookup.getOrNull()
        val cardText = card?.text?.trim()?.takeIf(String::isNotEmpty)
        var previous = ready
        if (previous != null && previous.baseText?.trim().orEmpty() != cardText.orEmpty()) {
            previous = null
            ready = null
            observe("context.summary.card_changed", JSONObject())
        }
        val from = previous?.coveredEnd ?: current
        if (previous != null) {
            if (boundary <= previous.coveredEnd) return
            val gap = RecentTurns.bytesBetween(history, previous.coveredEnd, boundary)
            val minimum = minExtensionBytes ?: maxOf(1L, (high - low) / 4)
            if (gap < minimum) return
        }
        val baseText = previous?.baseText ?: cardText
        launchLocked(Job(
            token = ++nextToken, from = from, to = boundary, history = history.toList(),
            previousText = previous?.text ?: cardText, baseText = baseText, signal = CancelSignal()
        ))
    }

    override fun preface(history: List<ChatMessage>): ChatMessage? = synchronized(lock) {
        val card = try { cards.read(cardId, path) } catch (failure: Throwable) {
            observe("context.summary.card_failed", JSONObject().put("action", "read")
                .put("message", failure.message.orEmpty().take(500)))
            return null
        }
        val text = card?.text?.trim().orEmpty()
        if (text.isEmpty()) null else ChatMessage(Role.USER, ConversationSummary.PREFACE + "\n" + text)
    }

    override fun tighten(): Boolean = synchronized(lock) {
        cancelRunningLocked()
        window.tighten()
    }

    override fun close() {
        synchronized(lock) { cancelRunningLocked() }
        ownedExecutor?.shutdownNow()
    }

    private fun restoreLocked(history: List<ChatMessage>) {
        if (restored) return
        val value = if (loadedStart <= history.size) loadedStart else 0
        window.restoreStart(value)
        restored = true
    }

    private fun launchLocked(job: Job) {
        running = job
        job.timer = timer.schedule({ timeout(job) }, timeoutMs, TimeUnit.MILLISECONDS)
        try {
            worker.execute { runJob(job) }
        } catch (failure: Throwable) {
            job.timer?.cancel(false)
            if (running === job) {
                running = null
                ready = null
                failed = true
            }
            observe("context.summary.failed", JSONObject().put("reason", "executor")
                .put("message", failure.message.orEmpty().take(500)))
        }
    }

    private fun timeout(job: Job) {
        val log = synchronized(lock) {
            if (running !== job) return
            job.timedOut = true
            job.signal.cancel()
            running = null
            ready = null
            failed = true
            true
        }
        if (log) observe("context.summary.timeout", JSONObject().put("timeoutMs", timeoutMs).put("covered", job.to))
    }

    private fun runJob(job: Job) {
        try {
            val chunks = synchronized(lock) {
                if (running !== job) return
                transcript(job.history, job.from, job.to)
            }
            var summary = job.previousText?.trim()?.takeIf(String::isNotEmpty)
            if (chunks.isEmpty()) {
                if (summary != null) {
                    complete(job, summary)
                } else {
                    fail(job, null, "empty")
                }
                return
            }
            for (chunk in chunks) {
                job.signal.ensureActive()
                val messages = listOf(
                    ChatMessage(Role.SYSTEM, ConversationSummary.INSTRUCTION),
                    ChatMessage(Role.USER, ConversationSummary.userPrompt(summary, chunk))
                )
                val raw = summarizer.summarize(messages, job.signal)
                job.signal.ensureActive()
                summary = cap(raw)
            }
            val text = summary?.trim().orEmpty()
            if (text.isEmpty()) fail(job, null, "empty") else complete(job, text)
        } catch (failure: Throwable) {
            fail(job, failure, if (failure is CancellationException) "cancelled" else "error")
        }
    }

    private fun cap(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.codePointCount(0, trimmed.length) <= ConversationSummary.MAX_CHARS) return trimmed
        val cut = trimmed.offsetByCodePoints(0, ConversationSummary.MAX_CHARS)
        val capped = trimmed.substring(0, cut).trimEnd()
        observe("context.summary.truncated", JSONObject().put("maxChars", ConversationSummary.MAX_CHARS))
        return capped
    }

    private fun complete(job: Job, text: String) {
        val accepted = synchronized(lock) {
            if (running !== job) return
            job.timer?.cancel(false)
            running = null
            ready = Ready(job.to, text, job.baseText)
            true
        }
        if (accepted) observe("context.summary.ready", JSONObject().put("covered", job.to).put("chars", text.length))
    }

    private fun fail(job: Job, failure: Throwable?, reason: String) {
        val accepted = synchronized(lock) {
            if (running !== job) return
            job.timer?.cancel(false)
            running = null
            ready = null
            failed = true
            true
        }
        if (accepted && !job.timedOut) {
            observe("context.summary.failed", JSONObject().put("reason", reason)
                .put("message", failure?.message.orEmpty().take(500)))
        }
    }

    private fun cancelRunningLocked() {
        running?.let { job ->
            job.timer?.cancel(false)
            job.signal.cancel()
        }
        running = null
        ready = null
        failed = false
    }

    private fun saveStateLocked() {
        val payload = JSONObject().put("start", window.currentStart()).apply {
            if (cardId == null) put("cardId", JSONObject.NULL) else put("cardId", cardId)
        }.toString()
        runCatching { saveState(payload) }.onFailure { failure ->
            observe("context.summary.state_failed", JSONObject().put("message", failure.message.orEmpty().take(500)))
        }
    }

    companion object {
        /** Generous for a small background call, short enough that one stuck request cannot hold up retries. */
        const val SUMMARY_TIMEOUT_MS = 60_000L
        /**
         * Start preparing once the sent part reaches 75% of the high mark: that leaves 25% of the
         * budget (150 KB, roughly 50k tokens) for the summary call to finish before the cut is due.
         */
        const val PREPARE_AT_FRACTION = 0.75
        /** Longest transcript sent to the summary model in one call; older pieces fold in steps. */
        private const val MAX_CHUNK_CHARS = 40_000

        private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "superagent-summary-timer").apply { isDaemon = true }
        }

        internal fun transcript(history: List<ChatMessage>, from: Int, to: Int): List<String> {
            val lines = ArrayList<String>()
            for (index in from until minOf(to, history.size)) {
                val message = history[index]
                when (message.role) {
                    Role.USER -> {
                        val text = message.content.orEmpty().trim()
                        if (text.isNotEmpty()) lines += "用户：$text"
                        if (message.images.isNotEmpty()) lines += "（这一条附有 ${message.images.size} 张图片，图片内容未放进摘要）"
                    }
                    Role.ASSISTANT -> {
                        val text = message.content.orEmpty().trim()
                        if (text.isNotEmpty()) lines += "助手：$text"
                        if (message.toolCalls.isNotEmpty())
                            lines += "（助手调用了工具：${message.toolCalls.joinToString("、") { it.name }}）"
                    }
                    Role.TOOL, Role.SYSTEM -> Unit
                }
            }
            return chunks(lines)
        }

        private fun chunks(lines: List<String>): List<String> {
            if (lines.isEmpty()) return emptyList()
            val result = ArrayList<String>()
            val current = StringBuilder()
            fun flush() {
                if (current.isNotEmpty()) {
                    result += current.toString()
                    current.setLength(0)
                }
            }
            for (line in lines) {
                var rest = line
                while (rest.isNotEmpty()) {
                    val room = MAX_CHUNK_CHARS - current.length - (if (current.isEmpty()) 0 else 1)
                    if (rest.length <= room) {
                        if (current.isNotEmpty()) current.append('\n')
                        current.append(rest)
                        rest = ""
                    } else {
                        if (room > 0) {
                            if (current.isNotEmpty()) current.append('\n')
                            current.append(rest, 0, room)
                            rest = rest.substring(room)
                        }
                        flush()
                    }
                }
            }
            flush()
            return result
        }
    }
}
