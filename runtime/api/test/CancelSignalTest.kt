package com.mindtravel.reduction.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class CancelSignalTest {

    @Test(timeout = 5000) fun failingAndReentrantHooksDoNotSuppressOtherRegisteredCleanup() {
        val signal = CancelSignal()
        val calls = AtomicInteger()
        signal.onCancel { throw IllegalStateException("synthetic cleanup failure") }
        signal.onCancel {
            calls.incrementAndGet()
            signal.onCancel { calls.incrementAndGet() }
            signal.cancel()
        }
        signal.onCancel { calls.incrementAndGet() }
        signal.cancel()
        signal.cancel()
        assertEquals(3, calls.get())
    }

    @Test(timeout = 10000) fun registrationRacingWithCancellationRunsTheHookExactlyOnce() {
        repeat(32) {
            val signal = CancelSignal()
            val start = CountDownLatch(1)
            val finished = CountDownLatch(2)
            val calls = AtomicInteger()
            val failure = AtomicReference<Throwable?>()
            val workers = listOf(
                thread(start = true, isDaemon = true) {
                    try { start.await(); signal.onCancel { calls.incrementAndGet() } }
                    catch (error: Throwable) { failure.compareAndSet(null, error) }
                    finally { finished.countDown() }
                },
                thread(start = true, isDaemon = true) {
                    try { start.await(); signal.cancel() }
                    catch (error: Throwable) { failure.compareAndSet(null, error) }
                    finally { finished.countDown() }
                }
            )
            start.countDown()
            try {
                assertTrue("registration/cancellation race did not finish", finished.await(2, TimeUnit.SECONDS))
                failure.get()?.let { throw AssertionError("worker failed", it) }
                signal.cancel()
                assertEquals(1, calls.get())
            } finally {
                workers.forEach { it.interrupt(); it.join(2000) }
            }
        }
    }

    @Test
    fun `cancel runs each hook once`() {
        val signal = CancelSignal()
        var runs = 0
        signal.onCancel { runs++ }
        signal.onCancel { runs++ }

        signal.cancel()
        signal.cancel()

        assertEquals(2, runs)
        assertTrue(signal.isCancelled)
    }

    @Test
    fun `a hook added after the signal fired runs at once`() {
        val signal = CancelSignal().apply { cancel() }
        var ran = false

        signal.onCancel { ran = true }

        assertTrue(ran)
    }

    @Test
    fun `ensureActive stays quiet until cancelled and then throws`() {
        val signal = CancelSignal()
        signal.ensureActive()
        assertFalse(signal.isCancelled)

        signal.cancel()

        try {
            signal.ensureActive()
            throw AssertionError("expected CancellationException")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun `a waiting hook is woken by cancel`() {
        val signal = CancelSignal()
        val woken = CountDownLatch(1)
        signal.onCancel { woken.countDown() }

        signal.cancel()

        assertTrue(woken.await(1, TimeUnit.SECONDS))
    }
}
