package com.mindtravel.reduction.app.desktophost.pairing

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Short, authenticated polls carry model output over the existing sealed request/reply relay. */
internal class PhoneDotStreams(private val slot: Semaphore, private val maxCharacters: Int = 2_000_000) {
    private class Run(val owner: UUID, val fingerprint: String, val checkCurrent: () -> Unit, val diagnostic: DiagnosticSpan?) {
        val monitor = Object()
        val signal = CancelSignal()
        val text = StringBuilder()
        var result: String? = null
        var error: String? = null
        var retryable = false
        var lastPoll = System.nanoTime()
        var ended = false
        var cancellationId: String? = null
    }
    private val runs = mutableMapOf<UUID, Run>()
    private val closed = mutableMapOf<UUID, Pair<UUID, String>>()

    @Synchronized fun start(owner: UUID, id: UUID, fingerprint: String, checkCurrent: () -> Unit = {},
                            diagnostic: () -> DiagnosticSpan? = { null },
                            claim: () -> PhoneModelRequestClaims.Claim? = { null },
                            query: (CancelSignal, (String) -> Unit, DiagnosticSpan?) -> String) {
        runs[id]?.let {
            require(it.owner == owner && it.fingerprint == fingerprint) { "模型请求标识已变化" }
            return
        }
        require(id !in closed) { "模型请求已经关闭，不能重复执行同一请求" }
        checkCurrent()
        check(runs.size < 16 && slot.tryAcquire()) { "电脑正在处理手机模型请求，请稍后重试" }
        val reservation = try { claim() } catch (failure: Exception) { slot.release(); throw failure }
        val context = try { diagnostic() } catch (failure: Exception) {
            System.err.println("Phone diagnostic context unavailable: " + failure.javaClass.simpleName)
            null
        }
        val run = Run(owner, fingerprint, checkCurrent, context)
        runs[id] = run
        context?.event("phone.stream.started", JSONObject().put("transportRequestId", id.toString())
            .put("authorizationGeneration", owner.toString()).put("requestDigest", fingerprint))
        Thread({
            var result: String? = null
            var failure: Exception? = null
            try {
                run.checkCurrent()
                result = query(run.signal, { delta -> synchronized(run.monitor) {
                    run.signal.ensureActive()
                    check(run.text.length + delta.length <= maxCharacters) { "手机模型回复过长" }
                    run.text.append(delta)
                    run.monitor.notifyAll()
                } }, context)
                run.checkCurrent()
            } catch (e: Exception) {
                failure = e
            } finally {
                synchronized(run.monitor) {
                    run.ended = true
                    run.result = result
                    run.error = when (failure) {
                        null -> null
                        is NetworkException -> failure.message ?: "电脑无法连接所选模型"
                        is java.util.concurrent.CancellationException -> "手机模型请求已取消"
                        else -> "电脑无法完成所选模型的请求"
                    }
                    run.retryable = failure is NetworkException
                    val outcome = if (run.signal.isCancelled || failure is java.util.concurrent.CancellationException) "cancelled"
                        else if (failure != null) "failed" else "returned"
                    val receipt = try { reservation?.finish(outcome, result, failure) } catch (error: Exception) {
                        context?.failure("phone.claim.receipt.failed", error, JSONObject().put("transportRequestId", id.toString()))
                        System.err.println("Phone execution receipt unavailable: " + error.javaClass.simpleName)
                        null
                    }
                    context?.event("phone.stream.finished", JSONObject().put("transportRequestId", id.toString())
                        .put("localExecutionEnded", true).put("receivedCharacters", run.text.length)
                        .put("resultAvailable", result != null).put("remoteExecution", "not_observed")
                        .putOpt("executionReceipt", receipt).put("receiptPersisted", reservation == null || receipt != null), outcome)
                    run.cancellationId?.let { cancellationId ->
                        context?.event("cancellation.observed", JSONObject().put("requestId", cancellationId)
                            .put("targetSpanId", context.spanId).put("stopped", true).put("effectKnown", true)
                            .put("scope", "local_phone_forward_worker").put("remoteExecution", "not_observed")
                            .put("evidence", JSONObject().put("boundary", "worker.finally").put("localExecutionEnded", true)), "cancelled")
                    }
                    slot.release()
                    run.monitor.notifyAll()
                }
            }
        }, "phone-dot-response").apply { isDaemon = true; start() }
        expire(id, run)
    }

    private fun expire(id: UUID, run: Run) {
        expiry.schedule({
            synchronized(this) {
                if (runs[id] === run) {
                    val idle = synchronized(run.monitor) { System.nanoTime() - run.lastPoll }
                    if (idle >= TimeUnit.SECONDS.toNanos(45)) cancel(run.owner, id) else expire(id, run)
                }
            }
        }, 45, TimeUnit.SECONDS)
    }

    fun read(owner: UUID, id: UUID, offset: Int): JSONObject {
        val run = synchronized(this) { runs[id]?.takeIf { it.owner == owner } } ?: error("手机模型请求已结束")
        fun verify() {
            try { run.checkCurrent() } catch (failure: Exception) { cancel(owner,id); throw failure }
        }
        verify()
        return synchronized(run.monitor) {
            run.lastPoll = System.nanoTime()
            require(offset in 0..run.text.length) { "手机模型回执位置无效" }
            if (offset == run.text.length && run.result == null && run.error == null) run.monitor.wait(2_000)
            val end = minOf(run.text.length, offset + 32_768).let {
                if (it < run.text.length && it > offset && Character.isHighSurrogate(run.text[it - 1])) it - 1 else it
            }
            JSONObject().put("delta", run.text.substring(offset, end)).apply {
                if (end == run.text.length) {
                    run.result?.let { put("result", it) }
                    run.error?.let { put("error", it).put("retryable", run.retryable) }
                }
            }
        }.also { verify() }
    }

    @Synchronized fun cancel(owner: UUID, id: UUID) {
        val run = runs[id]?.takeIf { it.owner == owner } ?: return
        runs.remove(id)
        closed[id] = owner to run.fingerprint
        var cancel = false
        synchronized(run.monitor) {
            if (!run.ended) {
                val cancellationId = UUID.randomUUID().toString()
                run.cancellationId = cancellationId
                run.diagnostic?.event("cancellation.requested", JSONObject().put("requestId", cancellationId)
                    .put("targetSpanId", run.diagnostic.spanId).put("transportRequestId", id.toString())
                    .put("boundary", "phone.stream.close"))
                cancel = true
            }
            run.monitor.notifyAll()
        }
        // Cancellation callbacks may wait for transport threads; never invoke them while holding the output monitor.
        if (cancel) run.signal.cancel()
    }

    @Synchronized fun cancelAll() {
        runs.toMap().forEach { (id, run) -> cancel(run.owner, id) }
    }

    private companion object {
        val expiry = Executors.newSingleThreadScheduledExecutor { Thread(it, "phone-dot-expiry").apply { isDaemon = true } }
    }
}
