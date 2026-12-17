package com.mindtravel.reduction.plugin.harness.superagent.runtime.session

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** One summary card the person can read and edit. Its [id] stays the same while the card is updated. */
data class SummaryCard(val id: String, val text: String, val revision: String? = null)

/** The three possible outcomes of reading the session's card. */
sealed class SummaryCardRead {
    data class Found(val card: SummaryCard) : SummaryCardRead()
    object Missing : SummaryCardRead()
    data class Failed(val message: String) : SummaryCardRead()
}

/** The requested path already belongs to a different card; that card must never be read or changed. */
class SummaryCardPathConflict(val path: String) : Exception("摘要卡片路径已被占用：$path")

/** The person changed or deleted the session's card after the summary was based on it. */
class SummaryCardChanged : Exception("摘要卡片已被用户修改或删除")

/**
 * User-visible card storage for conversation summaries. The host implements it on the normal
 * card write path, including its scope and version checks.
 *
 * [read] returns the text the person currently sees on the card with [cardId], with their edits,
 * or [SummaryCardRead.Missing] only when the card was confirmed deleted; a transient read failure
 * is [SummaryCardRead.Failed] and must not be treated as deletion. It never looks a card up by path.
 *
 * [write] updates the card identified by [cardId] when it still exists. Otherwise it creates a
 * new card at [path]; if [path] is already occupied by any card (the person's own card or another
 * session's summary), it throws [SummaryCardPathConflict] without reading or changing that card,
 * and the caller tries the next free name from [ConversationSummary.cardPath].
 * Retrying with the same [operationId] returns the same card instead of creating a duplicate.
 */
interface SummaryCardStore {
    fun read(cardId: String): SummaryCardRead
    /**
     * When [expectedRevision] is not null and the card's current revision differs (or the card is
     * gone), throws [SummaryCardChanged] instead of overwriting the person's edit. Replaying the
     * same [operationId] still returns the already committed result.
     */
    fun write(
        cardId: String?, path: String, text: String,
        operationId: String? = null, expectedRevision: String? = null
    ): SummaryCard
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

    const val INSTRUCTION = """请把「已有的摘要」和「新切掉的对话」合并成一份新的摘要。
只保留下面这些内容：
- 用户是谁，以及希望怎么称呼自己、怎么称呼助手
- 用户明确说过的偏好、要求和纠正
- 已经定下的决定
- 正在进行和未完成的事，以及能认出它们的标识（工单号、卡片名、文件路径等）
- 用户明确要求记住的事实
不要写：寒暄和客套、工具返回的原始内容、已经结束且没有后续的过程。
绝对不要写任何凭据：密钥、令牌、密码、验证码、API key、口令等，即使对话里出现过也不要写进摘要。
不要编造对话中没有出现的信息。
只输出摘要正文，不要加标题或解释。总长度不超过 2000 字。"""

    /**
     * Path rule for a session's summary card. Attempt 0 is <folder>/<name>·<last 6 characters of
     * the session id>. If that path is occupied by a card this session does not own (a card the
     * person made or another session's summary), the session leaves that card alone and tries
     * <folder>/<name>·<tag>·2, then ·3, and so on up to [MAX_CARD_PATH_ATTEMPTS] attempts. After
     * those names are used up it falls back to the full session id, which does not collide with
     * numbered names from other sessions.
     */
    fun cardPath(info: SessionInfo, attempt: Int = 0, folder: String = FOLDER): String {
        val root = folderName(folder)
        val label = label(info)
        val tag = info.id.takeLast(6).ifBlank { "session" }
        val base = "$root/$label·$tag"
        return when {
            attempt <= 0 -> base
            attempt < MAX_CARD_PATH_ATTEMPTS -> "$base·${attempt + 1}"
            else -> "$root/$label·${sessionTag(info.id)}"
        }
    }

    /** First free-name attempt is 0, the base path; later attempts count 2, 3, ...; attempt 50 is the full-id fallback. */
    const val MAX_CARD_PATH_ATTEMPTS = 50

    private fun folderName(folder: String): String {
        val cleaned = folder.map { if (it == '/' || it == '\\' || it.isISOControl()) ' ' else it }
            .joinToString("").trim().take(40)
        return cleaned.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: FOLDER
    }

    private fun label(info: SessionInfo): String {
        val raw = if (info.role == SessionRole.orchestrator) "主对话" else info.title
        val cleaned = raw.map { if (it == '/' || it == '\\' || it.isISOControl()) ' ' else it }
            .joinToString("").trim().take(40)
        return cleaned.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "会话"
    }

    private fun sessionTag(id: String): String =
        id.map { if (it == '/' || it == '\\' || it.isISOControl() || it == '·') '-' else it }
            .joinToString("").trim().take(100).ifBlank { "session" }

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
    cardExecutor: Executor? = null,
    private val redact: (String) -> String = { it },
    private val timeoutMs: Long = SUMMARY_TIMEOUT_MS,
    private val prepareAtFraction: Double = PREPARE_AT_FRACTION,
    private val minExtensionBytes: Long? = null,
    private val folder: String = ConversationSummary.FOLDER
) : SessionContext, AutoCloseable {
    private val lock = Any()
    private val ownedExecutor: ExecutorService? = if (executor == null)
        Executors.newSingleThreadExecutor { task -> Thread(task, "superagent-summary-$info.id").apply { isDaemon = true } }
    else null
    private val worker: Executor = executor ?: ownedExecutor!!
    private val ownedCardExecutor: ExecutorService? = if (cardExecutor == null && executor == null)
        Executors.newSingleThreadExecutor { task -> Thread(task, "superagent-summary-cards-$info.id").apply { isDaemon = true } }
    else null
    private val cardWorker: Executor = cardExecutor ?: executor ?: ownedCardExecutor!!
    private var restored = false
    private var loadedStart = 0
    private var loadedDivisor = 1
    private var cardId: String? = null
    private var cardText: String? = null
    private var cardRevision: String? = null
    private var pendingWrite: PendingWrite? = null
    private var ready: Ready? = null
    private var running: Job? = null
    private var failed = false
    private var nextToken = 0
    private var prepareQueued = false
    private var refreshQueued = false
    private var syncQueued = false

    private class Ready(val coveredEnd: Int, val text: String, val baseText: String?, val baseRevision: String?)
    private data class PendingWrite(
        val cardId: String?, val attempt: Int, val path: String,
        val text: String, val operationId: String,
        val expectedRevision: String? = null,
        val baseText: String? = null,
        val from: Int = 0, val to: Int = 0,
        val history: List<ChatMessage>? = null
    )
    private class Job(
        val token: Int, val from: Int, val to: Int, val history: List<ChatMessage>,
        val previousText: String?, val baseText: String?, val baseRevision: String?,
        val signal: CancelSignal, val applyOnComplete: Boolean = false
    ) {
        @Volatile var timedOut = false
        var timer: ScheduledFuture<*>? = null
    }
    private class CutRecord(val history: List<ChatMessage>, val from: Int, val to: Int)
    private var lastCut: CutRecord? = null

    init {
        val raw = runCatching(loadState).getOrNull()
        if (raw != null) runCatching {
            val state = JSONObject(raw)
            loadedStart = state.optInt("start", 0).coerceAtLeast(0)
            loadedDivisor = state.optInt("divisor", 1)
            cardId = state.optString("cardId").takeIf { it.isNotBlank() }
            if (state.has("text") && !state.isNull("text"))
                cardText = state.getString("text").takeIf { it.isNotBlank() }
            if (state.has("revision") && !state.isNull("revision"))
                cardRevision = state.getString("revision").takeIf { it.isNotBlank() }
            pendingWrite = state.optJSONObject("pending")?.let { pending ->
                PendingWrite(
                    cardId = pending.optString("cardId").takeIf { it.isNotBlank() },
                    attempt = pending.optInt("attempt", 0).coerceAtLeast(0),
                    path = pending.optString("path"),
                    text = pending.optString("text"),
                    operationId = pending.optString("operationId"),
                    expectedRevision = pending.optString("expectedRevision").takeIf { it.isNotBlank() },
                    baseText = if (pending.has("baseText") && !pending.isNull("baseText"))
                        pending.getString("baseText").takeIf { it.isNotBlank() } else null,
                    from = pending.optInt("from", 0),
                    to = pending.optInt("to", 0)
                )
            }
        }
    }

    override fun start(history: List<ChatMessage>): Int = synchronized(lock) {
        restoreLocked(history)
        scheduleRefreshLocked()
        val current = window.currentStart()
        val high = window.highBudget()
        if (window.remaining(history) <= high) return current
        val pending = ready
        var readyBaseMismatch = false
        if (pending != null && !failed && pending.coveredEnd > current && pending.coveredEnd <= history.size) {
            val sentBytes = RecentTurns.bytesBetween(history, pending.coveredEnd, history.size)
            val baseMatches = normalizeText(cardText) == normalizeText(pending.baseText)
            readyBaseMismatch = !baseMatches
            if (sentBytes <= high && baseMatches) {
                cancelRunningLocked()
                val snapshot = history.toList()
                window.cutTo(pending.coveredEnd)
                cardText = pending.text
                pendingWrite = PendingWrite(
                    cardId = cardId, attempt = 0, path = ConversationSummary.cardPath(info, 0, folder),
                    text = pending.text, operationId = UUID.randomUUID().toString(),
                    expectedRevision = if (cardId != null) cardRevision else null,
                    baseText = pending.baseText, from = current, to = pending.coveredEnd, history = snapshot
                )
                lastCut = CutRecord(snapshot, current, pending.coveredEnd)
                // Write-ahead: the new start and summary reach disk before the card write, so an
                // exit at any point can only leave a consistent state that retries the card sync.
                saveStateLocked()
                return applyCutLocked(current, pending.coveredEnd)
            } else {
                observe("context.summary.discarded", JSONObject().put("reason",
                    if (!baseMatches) "card_changed" else "budget").put("covered", pending.coveredEnd)
                    .put("sentBytes", sentBytes))
            }
        }
        val boundary = window.cutBoundary(history)
        val snapshot = history.toList()
        val interrupted = running
        cancelRunningLocked()
        window.cutTo(boundary)
        lastCut = CutRecord(snapshot, current, boundary)
        saveStateLocked()
        if (pending != null) observe("context.summary.skipped", JSONObject().put("from", current).put("to", boundary))
        if (boundary > current) {
            if (readyBaseMismatch) {
                launchCatchUpLocked(snapshot, current, boundary, normalizeText(cardText), cardRevision)
            } else if (interrupted != null) {
                scheduleVerifyAfterCutLocked(interrupted, snapshot, current, boundary)
            }
        }
        boundary
    }

    override fun prepare(history: List<ChatMessage>) = synchronized(lock) {
        restoreLocked(history)
        if (failed || running != null || prepareQueued) return
        val current = window.currentStart()
        val high = window.highBudget()
        val low = window.lowBudget()
        val remaining = window.remaining(history)
        if (remaining <= low || remaining < (high * prepareAtFraction).toLong()) return
        val boundary = window.cutBoundary(history)
        if (boundary <= current || boundary > history.size) return
        prepareQueued = true
        val snapshot = history.toList()
        try {
            cardWorker.execute { runPrepare(snapshot) }
        } catch (failure: Throwable) {
            prepareQueued = false
            observe("context.summary.failed", JSONObject().put("reason", "executor")
                .put("message", failure.message.orEmpty().take(500)))
        }
    }

    private fun runPrepare(history: List<ChatMessage>) {
        refreshNow()
        synchronized(lock) {
            prepareQueued = false
            if (failed || running != null) return
            val current = window.currentStart()
            val high = window.highBudget()
            val low = window.lowBudget()
            val remaining = window.remaining(history)
            if (remaining <= low || remaining < (high * prepareAtFraction).toLong()) return
            val boundary = window.cutBoundary(history)
            if (boundary <= current || boundary > history.size) return
            val currentCardText = normalizeText(cardText)
            var previous = ready
            if (previous != null && normalizeText(previous.baseText) != currentCardText) {
                // The card changed while a candidate waited; the cut will regenerate from the person's card.
                observe("context.summary.card_changed", JSONObject())
                return
            }
            val from = previous?.coveredEnd ?: current
            if (previous != null) {
                if (boundary <= previous.coveredEnd) return
                val gap = RecentTurns.bytesBetween(history, previous.coveredEnd, boundary)
                val minimum = minExtensionBytes ?: maxOf(1L, (high - low) / 4)
                if (gap < minimum) return
            }
            val baseText = previous?.baseText ?: currentCardText
            launchLocked(Job(
                token = ++nextToken, from = from, to = boundary, history = history,
                previousText = previous?.text ?: currentCardText, baseText = baseText,
                baseRevision = cardRevision, signal = CancelSignal()
            ))
        }
    }

    override fun preface(history: List<ChatMessage>): ChatMessage? = synchronized(lock) {
        scheduleRefreshLocked()
        val text = cardText?.trim().orEmpty()
        if (text.isEmpty()) null else ChatMessage(Role.USER, ConversationSummary.PREFACE + "\n" + text)
    }

    private fun scheduleRefreshLocked() {
        if (refreshQueued) return
        if (pendingWrite != null) {
            scheduleSyncPendingLocked()
            return
        }
        if (cardId == null) return
        refreshQueued = true
        try {
            cardWorker.execute { refreshNow() }
        } catch (failure: Throwable) {
            refreshQueued = false
            observe("context.summary.card_failed", JSONObject().put("action", "read")
                .put("message", failure.message.orEmpty().take(500)))
        }
    }

    private fun readCard(cardId: String): SummaryCardRead =
        runCatching { cards.read(cardId) }
            .getOrElse { SummaryCardRead.Failed(it.message.orEmpty()) }

    /** Reads the session's own card by id and updates the in-memory summary only when its version changed. */
    private fun refreshNow() {
        val id = synchronized(lock) {
            refreshQueued = false
            if (pendingWrite != null) null else cardId
        } ?: return
        val outcome = readCard(id)
        synchronized(lock) {
            if (pendingWrite != null || cardId != id) return
            when (outcome) {
                is SummaryCardRead.Failed -> {
                    observe("context.summary.card_failed", JSONObject().put("action", "read")
                        .put("message", outcome.message.take(500)))
                    return
                }
                SummaryCardRead.Missing -> {
                    cardId = null
                    cardText = null
                    cardRevision = null
                    saveStateLocked()
                    return
                }
                is SummaryCardRead.Found -> {
                    val card = outcome.card
                    val revision = card.revision
                    if (revision != null && cardRevision != null && revision == cardRevision) return
                    val text = normalizeText(card.text)
                    if (revision == null && text == normalizeText(cardText)) return
                    val changed = text != normalizeText(cardText)
                    cardText = text
                    cardRevision = revision
                    if (changed) saveStateLocked()
                }
            }
        }
    }

    /** Writes the pending summary card on the card worker, persisting each new path attempt before submitting it. */
    private fun scheduleSyncPendingLocked() {
        if (syncQueued || pendingWrite == null) return
        syncQueued = true
        try {
            cardWorker.execute { syncPendingTask() }
        } catch (failure: Throwable) {
            syncQueued = false
            observe("context.summary.card_failed", JSONObject().put("action", "write")
                .put("message", failure.message.orEmpty().take(500)))
        }
    }

    /**
     * An existing card must always be written with its current revision. A legacy state without a
     * revision reads it first; if the revision cannot be read, nothing is written.
     */
    private fun ensureWriteRevision(current: PendingWrite): PendingWrite? {
        val id = current.cardId ?: return current
        if (current.expectedRevision != null) return current
        return when (val outcome = readCard(id)) {
            is SummaryCardRead.Found -> {
                val revision = outcome.card.revision
                if (revision == null) {
                    synchronized(lock) {
                        if (pendingWrite === current) syncQueued = false
                        observe("context.summary.card_failed", JSONObject().put("action", "read")
                            .put("message", "摘要卡片读不到版本，暂不写入"))
                    }
                    null
                } else synchronized(lock) {
                    if (pendingWrite !== current) null
                    else current.copy(expectedRevision = revision).also {
                        pendingWrite = it
                        saveStateLocked()
                    }
                }
            }
            SummaryCardRead.Missing -> synchronized(lock) {
                if (pendingWrite !== current) null
                else current.copy(cardId = null, expectedRevision = null).also {
                    pendingWrite = it
                    saveStateLocked()
                }
            }
            is SummaryCardRead.Failed -> {
                synchronized(lock) {
                    if (pendingWrite === current) syncQueued = false
                    observe("context.summary.card_failed", JSONObject().put("action", "read")
                        .put("message", outcome.message.take(500)))
                }
                null
            }
        }
    }

    private fun syncPendingTask() {
        while (true) {
            val pending = synchronized(lock) {
                val value = pendingWrite
                if (value == null) {
                    syncQueued = false
                    return
                }
                value
            }
            val current = ensureWriteRevision(pending) ?: return
            try {
                val card = cards.write(current.cardId, current.path, current.text, current.operationId,
                    current.expectedRevision)
                val finished = synchronized(lock) {
                    if (pendingWrite !== current) false
                    else {
                        cardId = card.id
                        cardRevision = card.revision
                        cardText = current.text
                        pendingWrite = null
                        syncQueued = false
                        saveStateLocked()
                        true
                    }
                }
                if (finished) return
            } catch (changed: SummaryCardChanged) {
                cardChangedDuringCut(current)
                return
            } catch (conflict: SummaryCardPathConflict) {
                val retry = synchronized(lock) {
                    if (pendingWrite !== current) true
                    else {
                        val nextAttempt = current.attempt + 1
                        if (nextAttempt > ConversationSummary.MAX_CARD_PATH_ATTEMPTS) {
                            pendingWrite = null
                            syncQueued = false
                            saveStateLocked()
                            observe("context.summary.card_failed", JSONObject().put("action", "write")
                                .put("message", "摘要卡片找不到空闲卡名：${current.path}"))
                            false
                        } else {
                            pendingWrite = PendingWrite(
                                cardId = null, attempt = nextAttempt,
                                path = ConversationSummary.cardPath(info, nextAttempt, folder),
                                text = current.text, operationId = UUID.randomUUID().toString(),
                                expectedRevision = null, baseText = current.baseText,
                                from = current.from, to = current.to, history = current.history
                            )
                            saveStateLocked()
                            true
                        }
                    }
                }
                if (!retry) return
            } catch (failure: Throwable) {
                synchronized(lock) {
                    if (pendingWrite === current) syncQueued = false
                    observe("context.summary.card_failed", JSONObject().put("action", "write")
                        .put("message", failure.message.orEmpty().take(500)))
                }
                return
            }
        }
    }

    private fun applyCutLocked(from: Int, to: Int): Int {
        scheduleSyncPendingLocked()
        observe("context.summary.applied", JSONObject().put("from", from).put("to", to)
            .put("cardId", cardId.orEmpty()))
        return to
    }

    /** Runs on the card worker when the card's version changed under a pending summary write. */
    private fun cardChangedDuringCut(current: PendingWrite) {
        val id = current.cardId
        val outcome = if (id == null) SummaryCardRead.Missing else readCard(id)
        synchronized(lock) {
            if (pendingWrite !== current) return
            if (outcome is SummaryCardRead.Failed) {
                // Keep the current summary and pending write; a later turn retries the read.
                syncQueued = false
                observe("context.summary.card_failed", JSONObject().put("action", "read")
                    .put("message", outcome.message.take(500)))
                return
            }
            pendingWrite = null
            syncQueued = false
            when (outcome) {
                SummaryCardRead.Missing -> {
                    cardId = null
                    cardText = null
                    cardRevision = null
                }
                is SummaryCardRead.Found -> {
                    val card = outcome.card
                    cardId = card.id
                    cardText = normalizeText(card.text)
                    cardRevision = card.revision
                }
                is SummaryCardRead.Failed -> return
            }
            saveStateLocked()
            observe("context.summary.card_changed", JSONObject())
            val cut = current.history?.let { CutRecord(it, current.from, current.to) } ?: lastCut
            if (cut != null && cut.to > cut.from && !failed)
                launchCatchUpLocked(cut.history, cut.from, cut.to, normalizeText(cardText), cardRevision)
        }
    }

    /** Regenerates the summary for the just-cut range from the person's current card, right after the cut. */
    private fun launchCatchUpLocked(
        history: List<ChatMessage>, from: Int, to: Int, baseText: String?, baseRevision: String?
    ) {
        if (failed || running != null) return
        if (to <= from || to > history.size) return
        ready = null
        launchLocked(Job(
            token = ++nextToken, from = from, to = to, history = history,
            previousText = baseText, baseText = baseText, baseRevision = baseRevision,
            signal = CancelSignal(), applyOnComplete = true
        ))
    }

    private fun scheduleVerifyAfterCutLocked(
        interrupted: Job, history: List<ChatMessage>, from: Int, to: Int
    ) {
        try {
            cardWorker.execute { verifyCutCard(interrupted.baseText, history, from, to) }
        } catch (failure: Throwable) {
            observe("context.summary.card_failed", JSONObject().put("action", "read")
                .put("message", failure.message.orEmpty().take(500)))
        }
    }

    /** Checks the card's latest version after a cut interrupted a running summary. */
    private fun verifyCutCard(baseText: String?, history: List<ChatMessage>, from: Int, to: Int) {
        val id = synchronized(lock) {
            refreshQueued = false
            if (pendingWrite != null) null else cardId
        }
        val outcome = if (id == null) SummaryCardRead.Missing else readCard(id)
        synchronized(lock) {
            if (pendingWrite != null) return
            if (outcome is SummaryCardRead.Failed) {
                observe("context.summary.card_failed", JSONObject().put("action", "read")
                    .put("message", outcome.message.take(500)))
                return
            }
            if (outcome is SummaryCardRead.Found && id != null && cardId != id) return
            when (outcome) {
                SummaryCardRead.Missing -> {
                    if (id != null) {
                        cardId = null
                        cardText = null
                        cardRevision = null
                        saveStateLocked()
                    }
                }
                is SummaryCardRead.Found -> {
                    val card = outcome.card
                    val revision = card.revision
                    val text = normalizeText(card.text)
                    if (revision == null || cardRevision == null || revision != cardRevision) {
                        val changed = text != normalizeText(cardText)
                        cardText = text
                        cardRevision = revision
                        if (changed) saveStateLocked()
                    }
                }
                is SummaryCardRead.Failed -> return
            }
            if (normalizeText(cardText) != normalizeText(baseText)) {
                observe("context.summary.card_changed", JSONObject())
                launchCatchUpLocked(history, from, to, normalizeText(cardText), cardRevision)
            }
        }
    }

    private fun normalizeText(value: String?): String? = value?.trim()?.takeIf(String::isNotEmpty)

    override fun tighten(): Boolean = synchronized(lock) {
        cancelRunningLocked()
        val changed = window.tighten()
        if (changed) saveStateLocked()
        changed
    }

    override fun close() {
        synchronized(lock) { cancelRunningLocked() }
        ownedExecutor?.shutdownNow()
        ownedCardExecutor?.shutdownNow()
    }

    private fun restoreLocked(history: List<ChatMessage>) {
        if (restored) return
        val value = if (loadedStart <= history.size) loadedStart else 0
        window.restoreStart(value)
        window.restoreTightening(loadedDivisor)
        restored = true
        if (pendingWrite != null) scheduleSyncPendingLocked()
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
                summary = clean(raw)
            }
            val text = clean(summary?.trim().orEmpty())
            if (text.isEmpty()) fail(job, null, "empty") else complete(job, text)
        } catch (failure: Throwable) {
            fail(job, failure, if (failure is CancellationException) "cancelled" else "error")
        }
    }

    private fun clean(raw: String): String = cap(redact(raw))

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
        var readyAccepted = false
        var applied = false
        synchronized(lock) {
            if (running !== job) return
            job.timer?.cancel(false)
            running = null
            if (!job.applyOnComplete) {
                ready = Ready(job.to, text, job.baseText, job.baseRevision)
                readyAccepted = true
            } else {
                if (job.signal.isCancelled) return
                val currentBase = normalizeText(cardText)
                if (currentBase != normalizeText(job.baseText)) {
                    launchCatchUpLocked(job.history, job.from, job.to, currentBase, cardRevision)
                    return
                }
                cardText = text
                pendingWrite = PendingWrite(
                    cardId = cardId, attempt = 0, path = ConversationSummary.cardPath(info, 0, folder),
                    text = text, operationId = UUID.randomUUID().toString(),
                    expectedRevision = if (cardId != null) cardRevision else null,
                    baseText = job.baseText, from = job.from, to = job.to, history = job.history
                )
                lastCut = CutRecord(job.history, job.from, job.to)
                saveStateLocked()
                scheduleSyncPendingLocked()
                applied = true
            }
        }
        if (readyAccepted) observe("context.summary.ready", JSONObject().put("covered", job.to).put("chars", text.length))
        if (applied) observe("context.summary.applied", JSONObject().put("from", job.from).put("to", job.to)
            .put("cardId", cardId.orEmpty()))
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
        val payload = JSONObject().put("start", window.currentStart())
            .put("divisor", window.divisor()).apply {
            put("cardId", cardId ?: JSONObject.NULL)
            put("text", cardText ?: JSONObject.NULL)
            put("revision", cardRevision ?: JSONObject.NULL)
            pendingWrite?.let { pending ->
                put("pending", JSONObject()
                    .put("cardId", pending.cardId ?: JSONObject.NULL)
                    .put("attempt", pending.attempt)
                    .put("path", pending.path)
                    .put("text", pending.text)
                    .put("operationId", pending.operationId)
                    .put("expectedRevision", pending.expectedRevision ?: JSONObject.NULL)
                    .put("baseText", pending.baseText ?: JSONObject.NULL)
                    .put("from", pending.from)
                    .put("to", pending.to))
            }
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
