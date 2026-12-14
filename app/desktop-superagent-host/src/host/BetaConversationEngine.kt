package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WorkerSessions
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.logging.runtimeadapter.span
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** The master session and the inbox the beta conversation writes into. */
internal class BetaConversationRuntime(
    val masterId: String,
    val sessions: WorkerSessions,
    /** Present in the real host; absent keeps the transport-only engine tests working. */
    val workspace: WorkspaceRuntime? = null,
    /** A role model the master needs is missing; a turn must say so instead of waiting for it. */
    val problem: String? = null,
    /** The step inbox pictures are written to; the workspace supplies it in the real host. */
    val inbox: SessionInbox? = null,
    /** The workspaces the master may name this turn: names and writable flags, no paths. */
    val workspaces: List<JSONObject> = emptyList(),
)

/**
 * Sends a chat turn straight into the one master session and returns what it submitted as its
 * terminal answer. The whole answer arrives at once; this engine does not stream tokens.
 *
 * Before the prompt it records the user message as one engine trigger carrying only its own
 * thread, so the engine never hands the message to a running ticket on its own. The prompt lists
 * the open tickets as facts. A message saved while the master is handling a turn is delivered to
 * that running turn's next step, where the model sees it beside what it already saw. No
 * evaluation pass is requested: the stored trigger is removed from the thread's pending list in
 * the same command.
 */
internal class BetaConversationEngine(
    private val relay: BetaConversationRelay? = null,
    /** A turn that produces no terminal output in this window fails and releases the session. */
    private val turnTimeoutMs: Long = DEFAULT_TURN_TIMEOUT_MS,
    /** Records a picture turn that had to fall back to text; absent keeps unit tests silent. */
    private val diagnostics: DiagnosticLog? = null,
    private val open: () -> BetaConversationRuntime,
) : ChatEngine {
    override fun queued(previous: DispatchOrigin, origin: DispatchOrigin, text: String,
                        images: List<ChatImage>): Boolean {
        if (relay == null || origin.libraryId != previous.libraryId ||
            origin.conversationId != previous.conversationId) return false
        val runtime = try { open() } catch (failure: Throwable) {
            Logs.add("queued message could not open runtime: ${failure.javaClass.simpleName}: ${failure.message.orEmpty()}")
            return false
        }
        val workspace = runtime.workspace ?: return false
        if (runtime.problem != null || !runtime.sessions.exists(runtime.masterId) ||
            !runtime.sessions.running(runtime.masterId)) return false
        val prompt = try {
            preparePrompt(runtime, workspace, origin, text.trim())
        } catch (failure: Throwable) {
            Logs.add("queued message could not be recorded: ${failure.javaClass.simpleName}: ${failure.message.orEmpty()}")
            return false
        }
        relay.attach(runtime.masterId, runtime.sessions, workspace.inbox, workspace.lifetime)
        return runCatching { deliver(runtime, "steer:" + origin.messageId, prompt, images) }.isSuccess
    }

    private fun preparePrompt(runtime: BetaConversationRuntime, workspace: WorkspaceRuntime,
                              origin: DispatchOrigin, text: String): String {
        val message = receive(workspace, origin, text)
        return betaPrompt(message.first, message.second, runtime.workspaces, workspace.sessions::progress,
            workspace.store.triggers::get)
    }

    override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
        val userMessage = request.messages.lastOrNull { it.role == Role.USER }
        val text = userMessage?.content?.trim().orEmpty()
        val images = userMessage?.images.orEmpty()
        if (images.size > ChatImage.MAX_PER_MESSAGE) {
            callbacks.onFailed("图片数量超过单条消息上限，请分批发送")
            return
        }
        if (text.isEmpty()) {
            callbacks.onFailed("没有可发送的对话内容")
            return
        }
        val runtime = try { open() } catch (failure: Throwable) {
            callbacks.onFailed("对话处理启动失败：" + (failure.message ?: failure.javaClass.simpleName))
            return
        }
        val workspace = runtime.workspace
        // An unconfigured role model leaves the runtime paused without a master session. Say which
        // model is missing instead of recording a trigger nothing will answer.
        if (runtime.problem != null) {
            callbacks.onFailed(runtime.problem)
            return
        }
        if (workspace != null && !runtime.sessions.exists(runtime.masterId)) {
            callbacks.onFailed("主会话还没有准备好，请在设置中检查模型配置后再试。")
            return
        }
        val origin = request.origin
        val prompt = if (origin != null && workspace != null && relay != null) {
            try { preparePrompt(runtime, workspace, origin, text) } catch (failure: Throwable) {
                callbacks.onFailed(failure.message ?: failure.javaClass.simpleName)
                return
            }
        } else text
        relay?.attach(runtime.masterId, runtime.sessions, workspace?.inbox, workspace?.lifetime)
        if (relay != null) runThroughRelay(runtime, relay, request, prompt, images, callbacks)
        else runWithLocalListener(runtime, request, prompt, images, callbacks)
    }

    /** One quiet engine command: receive, keep the trigger out of eval, and read the open tickets. */
    private fun receive(workspace: WorkspaceRuntime,
                        origin: DispatchOrigin, text: String): Pair<Trigger, List<Ticket>> {
        return workspace.command {
            workspace.quietly {
                val trigger = betaUserTrigger(workspace, origin, text)
                record(workspace,trigger) to betaOpenTickets(workspace)
            }
        }.get()
    }

    private fun record(workspace: WorkspaceRuntime, trigger: Trigger): Trigger =
        workspace.store.atomic {
            workspace.engine.receive(trigger)
            val stored = workspace.store.triggers.get(trigger.id) ?: trigger
            val key = threadKey(stored.threads.first())
            workspace.store.threads.get(key)?.let { thread ->
                if (thread.pending.remove(stored.id)) workspace.store.threads.save(thread)
            }
            stored
        }

    private fun runThroughRelay(runtime: BetaConversationRuntime, relay: BetaConversationRelay,
                                request: ChatRequest, prompt: String, images: List<ChatImage>,
                                callbacks: ChatCallbacks) {
        val turn = relay.beginTurn(runtime.masterId, callbacks)
        val cancelHook = request.cancellation.onCancel {
            runtime.sessions.cancel(runtime.masterId)
            relay.cancelTurn(turn)
        }
        try {
            deliver(runtime, request.turnId, prompt, images)
                .toCompletableFuture().get(turnTimeoutMs, TimeUnit.MILLISECONDS)
            val answer = turn.answer.get(turnTimeoutMs, TimeUnit.MILLISECONDS)
            callbacks.onReplyCards(turn.cards)
            callbacks.onCompleted(answer)
        } catch (failure: TimeoutException) {
            // Release the session so this turn cannot occupy the next one; the user still gets a
            // readable terminal result instead of waiting forever.
            runtime.sessions.cancel(runtime.masterId)
            relay.cancelTurn(turn)
            callbacks.onFailed(NO_RESULT)
        } catch (failure: ExecutionException) {
            callbacks.onFailed((failure.cause ?: failure).message ?: "主会话没有产生答复")
        } catch (failure: CancellationException) {
            callbacks.onFailed(failure.message ?: "回复已取消")
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            callbacks.onFailed("回复已取消")
        } catch (failure: Throwable) {
            callbacks.onFailed(failure.message ?: failure.javaClass.simpleName)
        } finally {
            cancelHook.close()
            if (!turn.answer.isDone) relay.cancelTurn(turn)
        }
    }

    /**
     * A master prompt with the pictures from this turn. The fixed session transport takes text
     * only, so the message is written straight to its step inbox with the same `ChatMessage`
     * image shape the chat history already uses. Never dispatch a partial prompt.
     */
    private fun deliver(runtime: BetaConversationRuntime, requestId: String, prompt: String,
                        images: List<ChatImage>): java.util.concurrent.CompletionStage<Unit> {
        val inbox = runtime.workspace?.inbox ?: runtime.inbox
        if (images.isEmpty())
            return runtime.sessions.prompt(runtime.masterId, requestId, prompt, DeliveryMode.Steer)
        if (inbox == null) rejectImages(runtime.masterId, "inbox_unavailable")
        val message = SessionMessage(
            runtime.sessions.promptedId(requestId),
            JSONObject().put("role", Role.USER.wire).put("content", prompt)
                .put("images", JSONArray(images.map { image ->
                    JSONObject().put("name", image.name).put("mediaType", image.mediaType).put("base64", image.base64)
                })),
            JSONObject().put("kind", "dsh-superagent").put("form", "relay"),
        )
        val append = runCatching { inbox.append(runtime.masterId, message, SessionBox.nextStep) }
        val appended = append.getOrDefault(false)
        if (!appended && !inbox.holds(runtime.masterId, message.deliveryId().orEmpty()))
            rejectImages(runtime.masterId, "inbox_rejected: " +
                (append.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } ?: "message was not stored"))
        return runCatching { runtime.sessions.resume(runtime.masterId) }
            .getOrElse { failure -> rejectImages(runtime.masterId, "resume_failed: " +
                (failure.message ?: failure.javaClass.simpleName)) }
    }

    private fun rejectImages(sessionId: String, reason: String): Nothing {
        val log = diagnostics ?: DiagnosticLog.current
        runCatching {
            log?.span("superagent-beta-conversation-" + sessionId, "workspace.conversation",
                JSONObject().put("sessionId", sessionId))
                ?.event("conversation.image.rejected",
                    JSONObject().put("sessionId", sessionId).put("reason", reason), "incomplete")
        }
        error("无法确认图片已送达，已停止本轮，请检查会话后重试")
    }

    /** Transport-only path for tests that do not open a real runtime. */
    private fun runWithLocalListener(runtime: BetaConversationRuntime, request: ChatRequest,
                                     prompt: String, images: List<ChatImage>, callbacks: ChatCallbacks) {
        val terminal = AtomicBoolean()
        val answer = CompletableFuture<String>()
        val listener = object : NativeSessionListener {
            override fun output(sessionId: String, text: String) {
                if (sessionId == runtime.masterId && terminal.compareAndSet(false, true)) answer.complete(text)
            }

            override fun error(sessionId: String, failure: Throwable) {
                if (sessionId == runtime.masterId && terminal.compareAndSet(false, true))
                    answer.completeExceptionally(failure)
            }

            override fun idle(sessionId: String, cancelled: Boolean) {
                if (sessionId == runtime.masterId && terminal.compareAndSet(false, true))
                    answer.completeExceptionally(
                        if (cancelled) CancellationException("回复已取消")
                        else IllegalStateException("主会话这一轮没有产生答复"))
            }
        }
        val subscription = runtime.sessions.subscribe(listener)
        val cancelHook = request.cancellation.onCancel {
            runtime.sessions.cancel(runtime.masterId)
            if (terminal.compareAndSet(false, true)) answer.completeExceptionally(CancellationException("回复已取消"))
        }
        try {
            deliver(runtime, request.turnId, prompt, images)
                .toCompletableFuture().get(turnTimeoutMs, TimeUnit.MILLISECONDS)
            callbacks.onCompleted(answer.get(turnTimeoutMs, TimeUnit.MILLISECONDS))
        } catch (failure: TimeoutException) {
            runtime.sessions.cancel(runtime.masterId)
            if (terminal.compareAndSet(false, true)) answer.completeExceptionally(TimeoutException(NO_RESULT))
            callbacks.onFailed(NO_RESULT)
        } catch (failure: ExecutionException) {
            callbacks.onFailed((failure.cause ?: failure).message ?: "主会话没有产生答复")
        } catch (failure: CancellationException) {
            callbacks.onFailed(failure.message ?: "回复已取消")
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            callbacks.onFailed("回复已取消")
        } catch (failure: Throwable) {
            callbacks.onFailed(failure.message ?: failure.javaClass.simpleName)
        } finally {
            cancelHook.close()
            subscription.close()
        }
    }

    internal companion object {
        /** Longer than a normal model round, short enough that a stuck turn releases the next message. */
        const val DEFAULT_TURN_TIMEOUT_MS = 180_000L

        /** Existing host wording for a turn that produced no answer; no new user-visible text. */
        const val NO_RESULT = "主会话这一轮没有产生答复"
    }
}
