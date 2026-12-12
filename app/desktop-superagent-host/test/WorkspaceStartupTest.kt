package com.mindtravel.reduction.app.desktopsuperagent

import com.mindtravel.reduction.app.desktopsuperagent.host.WorkspaceStartup

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class WorkspaceStartupTest {
    @Test fun headlessRecoveryRunsOnceEvenAfterPagePaint() {
        val attempts=AtomicInteger()
        val recovered=CountDownLatch(1)
        WorkspaceStartup({
            attempts.incrementAndGet()
            recovered.countDown()
        },10,{ throw it }).use { startup ->
            startup.serverReady()
            assertTrue(recovered.await(3,TimeUnit.SECONDS))
            repeat(4) { startup.pageReady() }
        }
        assertEquals(1,attempts.get())
    }

    @Test fun startupReportsRecoveryFailureWithoutRestartingOnPagePaint() {
        val cause = IllegalStateException("test recovery failure")
        val observed = AtomicReference<Exception>()
        val reported = CountDownLatch(1)
        val attempts = AtomicInteger()
        val retried = CountDownLatch(1)
        WorkspaceStartup({
            if (attempts.incrementAndGet() == 1) throw cause
            retried.countDown()
        }, 10, { error ->
            observed.set(error)
            reported.countDown()
        }).use { startup ->
            startup.serverReady()
            assertTrue(reported.await(3, TimeUnit.SECONDS))
            startup.pageReady()
            assertFalse(retried.await(100, TimeUnit.MILLISECONDS))
        }
        assertSame(cause, observed.get())
        assertEquals(1, attempts.get())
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
