package com.mindtravel.reduction.app.desktophost.http

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI

class DesktopSourceHtmlTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun thePolicyIsTheDocumentedOne() {
        assertEquals(
            "sandbox allow-scripts; default-src 'none'; " +
                "script-src 'unsafe-inline' 'unsafe-eval' data: blob:; style-src 'unsafe-inline'; " +
                "img-src data: blob:; media-src data: blob:; font-src data:; connect-src data: blob:; " +
                "worker-src blob:; form-action 'none'; base-uri 'none'; webrtc 'block'",
            DesktopSourceHtml.POLICY,
        )
    }

    @Test
    fun thePolicyGrantsScriptsAndNoWayOut() {
        val directives = DesktopSourceHtml.POLICY.split(';').map { it.trim().split(' ') }.associate { it[0] to it.drop(1) }

        assertEquals(listOf("allow-scripts"), directives["sandbox"])
        assertEquals(listOf("'none'"), directives["default-src"])
        assertEquals(listOf("'none'"), directives["form-action"])
        // Nothing may name a network origin: every source is a keyword or a local scheme.
        val local = setOf("'none'", "'unsafe-inline'", "'unsafe-eval'", "'block'", "data:", "blob:", "allow-scripts")
        assertEquals(emptyList<String>(), directives.values.flatten().filterNot { it in local })
        assertNull(directives["frame-src"])
    }

    @Test
    fun thePageIsStreamedAsItIsWithTheLinkHandlerAfterIt() {
        val bytes = ByteArray(6 * 1024 * 1024) { (it % 251).toByte() }
        val page = temp.newFile("page.html").apply { writeBytes(bytes) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { DesktopSourceHtml.serve(it, page) }
        server.start()
        try {
            val connection = URI("http://127.0.0.1:${server.address.port}/card-source/html/x").toURL()
                .openConnection() as HttpURLConnection
            val body = connection.inputStream.use { it.readBytes() }
            val tail = DesktopSourceHtml.LINKS.toByteArray()

            assertEquals(DesktopSourceHtml.POLICY, connection.getHeaderField("Content-Security-Policy"))
            assertEquals("text/html", connection.getHeaderField("Content-Type"))
            assertEquals("nosniff", connection.getHeaderField("X-Content-Type-Options"))
            assertEquals("no-store", connection.getHeaderField("Cache-Control"))
            assertNull(connection.getHeaderField("Access-Control-Allow-Origin"))
            assertArrayEquals(bytes, body.copyOf(bytes.size))
            assertArrayEquals(tail, body.copyOfRange(bytes.size, body.size))
            assertTrue(DesktopSourceHtml.LINKS.contains("preventDefault"))
            assertFalse(DesktopSourceHtml.LINKS.contains("top."))
        } finally {
            server.stop(0)
        }
    }
}
