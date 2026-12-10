package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

/** AW07: every host operation enters the device gate before the settings gate. */
class PeerSettingsGateTest {
    private class FakePeer(private val settings: Any) : DesktopPeerAuthority {
        override fun current(): String? = "phone"

        override fun <T> withCurrent(action: (String?) -> T): T = synchronized(this) {
            assertFalse("settings gate was acquired before the device gate", Thread.holdsLock(settings))
            action("phone")
        }
    }

    @Test fun entersTheDeviceGateBeforeSettings() {
        val settings = Any()
        val gate = PeerSettingsGate(FakePeer(settings), settings)
        val seen = AtomicReference<String>()

        val result = gate.withCurrent { phone ->
            assertTrue("the settings gate must be held inside the device gate", Thread.holdsLock(settings))
            seen.set(phone)
            "ok"
        }

        assertEquals("ok", result)
        assertEquals("phone", seen.get())
    }

    @Test fun concurrentCallsBothFinish() {
        val settings = Any()
        val gate = PeerSettingsGate(FakePeer(settings), settings)
        val barrier = CyclicBarrier(2)
        val failures = AtomicReference<Throwable>()
        val start = CountDownLatch(1)

        val workers = (1..2).map {
            thread(name = "peer-settings-gate-test") {
                try {
                    start.await(2, TimeUnit.SECONDS)
                    barrier.await(2, TimeUnit.SECONDS)
                    gate.withCurrent { Thread.sleep(10) }
                } catch (failure: Throwable) {
                    failures.compareAndSet(null, failure)
                }
            }
        }
        start.countDown()
        workers.forEach { it.join(3_000) }

        assertFalse("both gate users must finish", workers.any { it.isAlive })
        failures.get()?.let { throw AssertionError("gate call failed", it) }
    }
}
