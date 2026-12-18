package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.api.NetworkException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

/** Relay gateway errors are retryable; pairing and version refusals are not. */
class PhoneRelayStatusTest {
    @Volatile private var status = 200
    // A bare HTTP/1.1 responder: the Android unit-test classpath has no JDK HTTP server.
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val serving = Thread {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: Exception) { break }
            socket.use {
                val input = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                var length = 0
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                }
                repeat(length) { input.read() }
                it.getOutputStream().write(("HTTP/1.1 $status Fixture\r\nContent-Type: application/json\r\n" +
                    "Content-Length: 2\r\nConnection: close\r\n\r\n{}").toByteArray(Charsets.ISO_8859_1))
            }
        }
    }.apply { isDaemon = true; start() }
    private val client = PhoneRelayClient("http://127.0.0.1:${server.localPort}")

    @After fun stop() = server.close()

    private fun control() = runCatching { client.sync("control", "credential", JSONObject()) }.exceptionOrNull()

    @Test fun gatewayErrorsAreNetworkFailures() {
        for (code in listOf(502, 503, 504)) {
            status = code
            val failure = control()
            assertTrue("$code: $failure", failure is NetworkException)
            assertEquals("电脑暂时不可用", failure?.message)
        }
    }

    @Test fun pairingAndVersionRefusalsStayFinal() {
        for (code in listOf(401, 403, 409, 426)) {
            status = code
            val failure = control()
            assertTrue("$code: $failure", failure is IllegalStateException)
        }
        status = 200
        assertNull(control())
    }
}
