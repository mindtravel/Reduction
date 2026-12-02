package com.mindtravel.reduction.checks.application.model

import com.mindtravel.reduction.plugin.model.adapters.DeepSeekHttp

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.logging.diagnostics.Logs
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.time.Instant

class ModelResponseLogTest {
    @Test fun recordsEachRequestTimeHostAndStatusWithoutPrivatePayloads() {
        val server = ServerSocket(0,2,InetAddress.getByName("127.0.0.1"))
        val staff = Executors.newSingleThreadExecutor()
        val responses = staff.submit {
            for (status in listOf(401,200)) server.accept().use { client ->
                client.soTimeout=5000
                val input=client.getInputStream().bufferedReader()
                var length=0
                while (true) {
                    val line=input.readLine() ?: error("Missing HTTP headers")
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:",ignoreCase=true)) length=line.substringAfter(':').trim().toInt()
                }
                repeat(length) { check(input.read()>=0) }
                val text=if(status==401)"fixture-private-provider-error" else "data: [DONE]\n\n"
                val headers="HTTP/1.1 $status Fixture\r\nContent-Length: ${text.length}\r\nConnection: close\r\n\r\n"
                client.getOutputStream().write((headers+text).toByteArray(Charsets.US_ASCII))
            }
        }
        try {
            val transport=DeepSeekHttp(baseUrl="http://127.0.0.1:${server.localPort}", log=Logs::add)
            val before=Logs.since(0).second
            val input=JSONObject().put("text","fixture-private-question")
            try {
                transport.stream("/private-path","fixture-private-key",input) {}
                fail("Expected HTTP 401")
            } catch (e: ApiException) { assertTrue(e.message!!.contains("HTTP 401")) }
            transport.stream("/private-path","fixture-private-key",input) {}
            val events=Logs.since(before).first.filter { it.contains("模型请求 ") && it.contains(" · 127.0.0.1 · HTTP ") }
            assertEquals(listOf("401","200"),events.map { it.substringAfterLast("HTTP ") })
            for (event in events) {
                Instant.parse(event.substringAfter("模型请求 ").substringBefore(" · "))
                assertFalse(event.contains("fixture-private"))
                assertFalse(event.contains("private-path"))
            }
            responses.get(5,java.util.concurrent.TimeUnit.SECONDS)
        } finally { server.close();staff.shutdownNow() }
    }
}
