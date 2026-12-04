package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.api.NetworkException
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

/** Retry one network operation while its ticket still owns its execution scope. */
internal class ChiefNetworkRetry(
    private val cancellation: CancelSignal,
    private val checkActive: () -> Unit,
    private val recordRetry: (Int) -> Unit,
    private val wait: (CancelSignal, Long) -> Unit = { signal, delay ->
        val wake = CountDownLatch(1)
        signal.onCancel(wake::countDown).use { wake.await(delay, TimeUnit.MILLISECONDS) }
    }
) : com.mindtravel.reduction.runtime.api.ToolOperationRetry {
    class Exhausted(cause: Exception) : ApiException("连接重试三次后仍失败：" + cause.message, cause) {
        companion object { const val KIND = "network_retries_exhausted" }
    }

    override fun <T> run(operation: () -> T): T {
        var retries = 0
        while (true) {
            cancellation.ensureActive()
            checkActive()
            try {
                return operation()
            } catch (error: Exception) {
                cancellation.ensureActive()
                if (!transient(error)) throw error
                if (retries == delays.size) throw Exhausted(error)
                recordRetry(retries + 1)
                wait(cancellation, delays[retries++])
            }
        }
    }

    /** The shared Harness retries one inference while keeping earlier executed receipts intact. */
    fun policy() = object : com.mindtravel.reduction.runtime.lifecycle.loop.HarnessRetryPolicy {
        override val maximumAttempts = delays.size + 1
        override fun delay(failure: Exception, failedAttempt: Int): Long? {
            cancellation.ensureActive()
            checkActive()
            if (!transient(failure) || failedAttempt > delays.size) return null
            recordRetry(failedAttempt)
            return delays[failedAttempt - 1]
        }
        override fun exhausted(failure: Exception): Exception = if (transient(failure)) Exhausted(failure) else failure
    }

    private companion object {
        val delays = longArrayOf(15_000, 30_000, 60_000)
        fun transient(error: Exception): Boolean = when (error) {
            is HttpStatusException -> error.status == 408 || error.status == 429 || error.status in 500..599
            is NetworkException -> (error.cause as? SSLException)?.let { it is SSLHandshakeException && it.cause is EOFException } ?: true
            is SocketTimeoutException, is SocketException, is EOFException, is java.net.UnknownHostException -> true
            is SSLHandshakeException -> error.cause is EOFException
            else -> false
        }
    }
}
