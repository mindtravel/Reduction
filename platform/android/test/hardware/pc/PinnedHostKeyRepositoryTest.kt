package com.mindtravel.reduction.platform.android.hardware.pc

import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.platform.android.pc.HostPins
import com.mindtravel.reduction.platform.android.pc.PinnedHostKeyRepository
import com.mindtravel.reduction.platform.android.pc.verifySshSession

import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.ControlledSession
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.mindtravel.reduction.runtime.api.CancelSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PinnedHostKeyRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val first = PcProfile("Example.COM", 22, "one")
    private val otherPort = PcProfile("example.com", 2200, "two")
    private val otherHost = PcProfile("different.example", 22, "one")

    private fun key(value: Byte): ByteArray {
        val type = "ssh-ed25519".toByteArray()
        return ByteBuffer.allocate(4 + type.size + 4 + 32)
            .putInt(type.size).put(type).putInt(32).put(ByteArray(32) { value }).array()
    }

    @Test
    fun cancelledHandshakeDisconnectsBeforeSavingThePin() {
        val pins = HostPins(temp.newFolder())
        val candidate = ControlledSession { ChannelExec() }
        val entered = CountDownLatch(1)
        candidate.onConnect = Runnable {
            entered.countDown()
            check(candidate.disconnectObserved.await(3, TimeUnit.SECONDS))
        }
        val jsch = object : JSch() {
            override fun getSession(user: String, host: String, port: Int): Session = candidate
        }
        val signal = CancelSignal()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<Session> { verifySshSession(jsch, pins, first,
                PinnedHostKeyRepository.fingerprint(key(1)), signal) }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            signal.cancel()
            val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(1, TimeUnit.SECONDS) }
            assertTrue(error.cause is CancellationException)
            assertTrue(candidate.disconnected.get() > 0)
            assertNull(pins.stored(first))
        } finally { signal.cancel(); worker.shutdownNow(); worker.awaitTermination(2, TimeUnit.SECONDS) }
    }

    @Test
    fun unseenHostRequiresTrustedFingerprintAndChangedKeyCannotReplaceIt() {
        val pins = HostPins(temp.root)
        val a = key(1)
        val b = key(2)
        val fp = PinnedHostKeyRepository.fingerprint(a)
        assertThrows(IllegalStateException::class.java) { pins.expected(null, null) }
        assertThrows(IllegalArgumentException::class.java) { pins.expected(null,"SHA256:short") }
        val expected = pins.expected(null, fp + "=")
        val check = PinnedHostKeyRepository(expected)
        assertEquals(HostKeyRepository.OK,check.check("Example.COM",a))
        assertEquals(HostKeyRepository.CHANGED,check.check("Example.COM",b))
        assertEquals(HostKeyRepository.NOT_INCLUDED,check.check("Example.COM",null))
        assertThrows(IllegalArgumentException::class.java) { pins.recordVerified(first,null,expected,b) }
        assertNull(pins.stored(first))
        pins.recordVerified(first,null,expected,a)
        assertEquals(fp,HostPins(temp.root).stored(first.copy(host="example.com.",user="two")))
        assertNull(pins.stored(otherPort))
        assertNull(pins.stored(otherHost))
    }

    @Test
    fun unscopedPinsNeverAuthorizeHostsAndRotationRefusesStalePromotion() {
        val original = key(1); val rotated = key(2); val other = key(3)
        val a = PinnedHostKeyRepository.fingerprint(original)
        val b = PinnedHostKeyRepository.fingerprint(rotated)
        val c = PinnedHostKeyRepository.fingerprint(other)
        File(temp.root,"host_key.txt").writeText(a)
        val pins = HostPins(temp.root)
        assertNull(pins.stored(first))
        assertThrows(IllegalStateException::class.java) { pins.expected(pins.stored(first), null) }
        assertEquals(HostKeyRepository.CHANGED,PinnedHostKeyRepository(a).check(first.host,rotated))
        pins.recordVerified(first,null,a,original)
        pins.recordVerified(otherPort,null,c,other)
        pins.recordVerified(first,a,b,rotated)
        assertEquals(b,pins.stored(first))
        assertEquals(c,pins.stored(otherPort))
        assertNull(pins.stored(otherHost))
        assertEquals(a,File(temp.root,"host_key.txt").readText())
        assertThrows(IllegalStateException::class.java) { pins.recordVerified(first,a,a,original) }
        assertEquals(b,HostPins(temp.root).stored(first))
    }
}
