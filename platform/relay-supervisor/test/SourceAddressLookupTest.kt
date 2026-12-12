package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SourceAddressLookupTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `the cache queries once per interval and refreshes when it elapses`() {
        val clock = FakeClock(1_000)
        var calls = 0
        val query = SourceAddressLookup {
            calls += 1
            "192.0.2.$calls"
        }
        val cache = CachingSourceAddressLookup(query, clock, refreshMillis = 5_000)

        assertEquals("192.0.2.1", cache.sourceAddress())
        assertEquals("192.0.2.1", cache.sourceAddress())
        clock.advance(4_999)
        assertEquals("192.0.2.1", cache.sourceAddress())
        clock.advance(1)
        assertEquals("192.0.2.2", cache.sourceAddress())
        assertEquals(2, calls)
    }

    @Test
    fun `a failing query yields no address and is retried without an exception`() {
        val clock = FakeClock()
        var calls = 0
        val query = SourceAddressLookup {
            calls += 1
            when (calls) {
                1 -> throw IOException("powershell disappeared")
                2 -> throw IllegalStateException("query timed out")
                else -> "192.0.2.9"
            }
        }
        val cache = CachingSourceAddressLookup(query, clock, refreshMillis = 1_000)

        assertNull(cache.sourceAddress())
        clock.advance(1_000)
        assertNull(cache.sourceAddress())
        clock.advance(1_000)
        assertEquals("192.0.2.9", cache.sourceAddress())
        assertEquals(3, calls)
    }

    @Test
    fun `invalidating the cache refreshes below the interval`() {
        val clock = FakeClock()
        var calls = 0
        val query = SourceAddressLookup {
            calls += 1
            "192.0.2.$calls"
        }
        val cache = CachingSourceAddressLookup(query, clock, refreshMillis = 60_000)
        assertEquals("192.0.2.1", cache.sourceAddress())

        clock.advance(1)
        cache.invalidate()

        assertEquals("192.0.2.2", cache.sourceAddress())
        assertEquals(2, calls)
    }

    @Test
    fun `the supervisor refreshes the address after the tunnel exits`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val stopped = RelayIntent(desired = RelayIntent.Desired.Stopped)
        val source = MutableIntentSource(running, temporary.newFolder("tunnel-exit").toPath())
        val launcher = FakeLauncher()
        val probe = MutableListenerProbe(listening = true)
        val underlying = MutableSourceAddress("192.0.2.10")
        val clock = FakeClock()
        val cache = CachingSourceAddressLookup(underlying, clock, refreshMillis = 1_000_000_000)
        val settings = RelaySettings(pollMillis = 10, restartBackoffMillis = 100)
        val supervisor = RelaySupervisor(
            source,
            launcher,
            clock,
            settings,
            localPort = 18_781,
            listenerProbe = probe,
            sourceAddressLookup = cache,
        )
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        try {
            awaitUntil("the tunnel never started") { launcher.tunnelHandles.size == 1 }
            assertEquals("192.0.2.10", launcher.tunnelSourceAddresses.single())
            val callsBeforeExit = underlying.calls.get()

            underlying.address = "192.0.2.11"
            launcher.tunnelHandles.single().killExternally()

            awaitUntil("the tunnel did not recover after exit") { launcher.tunnelHandles.size >= 2 }
            assertEquals("192.0.2.11", launcher.tunnelSourceAddresses.last())
            assertTrue(
                "the address was not queried again after the tunnel exited",
                underlying.calls.get() > callsBeforeExit,
            )
        } finally {
            source.intent = stopped
            assertEquals(SupervisorOutcome.STOPPED, future.get(5, TimeUnit.SECONDS))
            executor.shutdownNow()
        }
    }

    @Test
    fun `the portable lookup returns a real local IPv4 address on Linux`() {
        val target = NetworkInterface.getNetworkInterfaces().toList()
            .firstOrNull { networkInterface ->
                networkInterface.inetAddresses.toList().any { it is Inet4Address }
            }
        assumeTrue("the host has no interface with an IPv4 address", target != null)
        val expected = target!!.inetAddresses.toList()
            .filterIsInstance<Inet4Address>()
            .first()
            .hostAddress

        assertEquals(expected, NetworkInterfaceSourceAddress(target.name).sourceAddress())
    }

    @Test
    fun `the Windows lookup reports no address instead of throwing when it cannot query`() {
        assertNull(WindowsSourceAddress("WLAN", systemRoot = null).sourceAddress())
        assertNull(WindowsSourceAddress("WLAN", systemRoot = "/definitely/missing/root").sourceAddress())
    }

    @Test
    fun `the lookup is chosen from the platform at runtime`() {
        assertTrue(platformSourceAddressLookup("WLAN", "Windows 11", null) is WindowsSourceAddress)
        assertTrue(platformSourceAddressLookup("eth0", "Linux", null) is NetworkInterfaceSourceAddress)
    }
}
