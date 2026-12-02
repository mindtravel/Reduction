package com.mindtravel.reduction.platform.android.hardware.update

import com.mindtravel.reduction.platform.android.update.UpdateClient
import com.mindtravel.reduction.runtime.api.ApiException
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.MessageDigest

class UpdateResumeTest {
    @get:Rule val temp = TemporaryFolder()
    private val manifest = "https://updates.example.org/Reduction/manifest.json"
    private val bytes = "exact update bytes from a test server".toByteArray()
    private val offset = 8
    private val tag = "\"fixture-v1\""
    private val destination get() = temp.root.resolve("fixture.apk")

    private fun digest(payload: ByteArray = bytes): String =
        MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

    private fun client(reply: (Request) -> Response) =
        UpdateClient(OkHttpClient.Builder().addInterceptor { reply(it.request()) }.build())

    private fun response(request: Request, code: Int = 200, body: ResponseBody = bytes.toResponseBody(),
                         etag: String? = tag, range: String? = null): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("synthetic update response").body(body)
            .apply {
                if (etag != null) header("ETag", etag)
                if (range != null) header("Content-Range", range)
            }.build()

    private fun interruptedBody() = object : ResponseBody() {
        private val wire = object : Source {
            private var sent = 0

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (byteCount == 0L) return 0
                if (sent == offset) throw IOException("simulated connectivity loss")
                val count = minOf(byteCount, (offset - sent).toLong()).toInt()
                sink.write(bytes, sent, count)
                sent += count
                return count.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()

        override fun contentLength(): Long = bytes.size.toLong()
        override fun contentType(): MediaType? = null
        override fun source(): BufferedSource = wire
    }

    private fun interrupt(etag: String? = tag) {
        val first = client { request ->
            assertNull(request.header("Range"))
            assertEquals("identity", request.header("Accept-Encoding"))
            response(request, body = interruptedBody(), etag = etag)
        }
        assertThrows(IOException::class.java) {
            first.downloadFile(manifest, "fixture.apk", digest(), destination)
        }
        assertFalse(destination.exists())
    }

    private fun assertRange(request: Request) {
        assertEquals("bytes=$offset-", request.header("Range"))
        assertEquals(tag, request.header("If-Range"))
    }

    private fun validRange(request: Request) =
        response(request, 206, bytes.copyOfRange(offset, bytes.size).toResponseBody(),
            range = "bytes $offset-${bytes.lastIndex}/${bytes.size}")

    @Test fun reconnectContinuesAfterRecreatingClientAndOnlyPublishesVerifiedBytes() {
        interrupt()
        val updates = mutableListOf<Int>()
        val next = client { request ->
            assertRange(request)
            validRange(request)
        }
        next.downloadFile(manifest, "fixture.apk", digest(), destination, onProgress = { updates += it })
        assertArrayEquals(bytes, destination.readBytes())
        assertTrue(updates.first() in 1..99)
        assertEquals(100, updates.last())
        assertEquals(listOf(destination.name), temp.root.list()!!.toList())
    }

    @Test fun fullResponseDuringResumeTruncatesThePartialFileBeforeWriting() {
        interrupt()
        val next = client { request ->
            assertRange(request)
            response(request, etag = "\"different-tag\"")
        }
        next.downloadFile(manifest, "fixture.apk", digest(), destination)
        assertArrayEquals(bytes, destination.readBytes())
    }

    @Test fun invalidContentRangeCausesOneCleanRetry() {
        interrupt()
        val calls = mutableListOf<Request>()
        val next = client { request ->
            calls += request
            if (calls.size == 1) {
                assertRange(request)
                response(request, 206, bytes.copyOfRange(offset, bytes.size).toResponseBody(),
                    range = "bytes ${offset - 1}-${bytes.lastIndex}/${bytes.size}")
            } else {
                assertNull(request.header("Range"))
                assertNull(request.header("If-Range"))
                response(request)
            }
        }
        next.downloadFile(manifest, "fixture.apk", digest(), destination)
        assertEquals(2, calls.size)
        assertArrayEquals(bytes, destination.readBytes())
    }

    @Test fun weakEtagAndDifferentDigestCannotReuseTheExistingOffset() {
        interrupt("W/$tag")
        assertTrue(temp.root.list()!!.isEmpty())
        interrupt()
        val next = client { request ->
            assertNull(request.header("Range"))
            response(request, body = "new payload".toResponseBody())
        }
        val previous = "already verified bytes"
        destination.writeText(previous)
        assertThrows(ApiException::class.java) {
            next.downloadFile(manifest, "fixture.apk", "0".repeat(64), destination)
        }
        assertEquals(previous, destination.readText())
        assertEquals(listOf(destination.name), temp.root.list()!!.toList())
    }
}
