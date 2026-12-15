package com.mindtravel.reduction.app.desktopsuperagent.host

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The standing-reply queue must not lose a result that is queued while a flush is running. */
class BetaConversationRelayTest {
    @Test fun aResultQueuedDuringAFlushIsStillDelivered() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val delivered = CopyOnWriteArrayList<String>()
        val relay = BetaConversationRelay(
            conversation = { error("no conversation in this test") },
            deliver = { _, summary, _, _, _, _, _ ->
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                delivered += summary
                true
            },
        )
        try {
            relay.deliverHostCause("第一条结果")
            assertTrue("the first flush did not start", entered.await(5, TimeUnit.SECONDS))
            // This lands while the first flush is still inside deliver(); it must not be forgotten.
            relay.deliverHostCause("第二条结果")
            release.countDown()

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (delivered.size < 2 && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("a result queued during a flush was lost: $delivered",
                delivered.containsAll(listOf("第一条结果", "第二条结果")))
        } finally {
            release.countDown()
            relay.close()
        }
    }
}
