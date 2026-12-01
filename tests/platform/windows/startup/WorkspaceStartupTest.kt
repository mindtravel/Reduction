package com.mindtravel.reduction.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class WorkspaceStartupTest {
    @Test fun headlessRecoveryRetriesAndPaintCannotStartItTwice() {
        val attempts=AtomicInteger()
        val failures=AtomicInteger()
        val recovered=CountDownLatch(1)
        WorkspaceStartup({
            if (attempts.incrementAndGet()==1) error("test failure")
            recovered.countDown()
        },10,{ failures.incrementAndGet() }).use { startup ->
            startup.serverReady()
            assertTrue(recovered.await(3,TimeUnit.SECONDS))
            repeat(4) { startup.pageReady() }
        }
        assertEquals(2,attempts.get())
        assertEquals(1,failures.get())
    }
    @Test fun closedHostCannotReopenAWorkspace() {
        val opened=CountDownLatch(1)
        val startup=WorkspaceStartup({ opened.countDown() },1000,{ throw it })
        startup.serverReady()
        startup.close()
        startup.pageReady()
        assertFalse(opened.await(100,TimeUnit.MILLISECONDS))
    }
}
