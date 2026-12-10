package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WorkerSessions
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** The master session and the inbox the beta conversation writes into. */
internal class BetaConversationRuntime(val masterId: String, val sessions: WorkerSessions)

/**
 * Sends a chat turn straight into the one master session and returns what it submitted as its
 * terminal answer. The whole answer arrives at once; this engine does not stream tokens.
 */
internal class BetaConversationEngine(private val open: () -> BetaConversationRuntime) : ChatEngine {
    override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
        val text = request.messages.lastOrNull { it.role == Role.USER }?.content?.trim().orEmpty()
        if (text.isEmpty()) {
            callbacks.onFailed("没有可发送的对话内容")
            return
        }
        val runtime = try { open() } catch (failure: Throwable) {
            callbacks.onFailed(failure.message ?: failure.javaClass.simpleName)
            return
        }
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
            runtime.sessions.prompt(runtime.masterId, request.turnId, text, DeliveryMode.Steer).toCompletableFuture().get()
            callbacks.onCompleted(answer.get())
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
}
