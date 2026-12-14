package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.model.support.codex.CodexSubscription
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.StringWriter

class CodexSubscriptionTest {
    @Test fun readOnlyHandshakeAndIdentity() {
        val observations = JSONArray()
        fun check(reply: String, expected: CodexSubscription.Status) {
            val sent = StringWriter()
            val response = """{"id":1,"result":{"userAgent":"fixture"}}
                |{"method":"account/updated","params":{"authMode":"chatgpt"}}
                |$reply
            """.trimMargin()
            val observed = CodexSubscription.exchange(response.reader().buffered(), sent.buffered())
            val requests = sent.toString().trim().lines().map(::JSONObject)
            assertEquals(listOf("initialize", "initialized", "account/read"), requests.map { it.getString("method") })
            assertEquals(false, requests.last().getJSONObject("params").getBoolean("refreshToken"))
            assertEquals(expected, observed)
            observations.put(observed.name)
        }
        check("""{"id":2,"result":{"account":{"type":"chatgpt","email":"secret@example.invalid","planType":"plus"}}}""", CodexSubscription.Status.Ready)
        check("""{"id":2,"result":{"account":null}}""", CodexSubscription.Status.SignedOut)
        for (kind in listOf("apiKey","unknown","chatgptAuthTokens")) {
            check("""{"id":2,"result":{"account":{"type":"$kind"}}}""", CodexSubscription.Status.WrongAuth)
        }
        for (reply in listOf("not JSON", """{"id":2,"result":{}}""", """{"id":2,"error":{"message":"secret"}}""",
            """{"id":3,"result":{"account":{"type":"chatgpt"}}}""")) check(reply, CodexSubscription.Status.Unavailable)
        assertFalse(observations.toString().contains("secret"))
        System.getenv("REDUCTION_CODEX_TRACE")?.let { File(it).writeText(observations.toString()) }
    }

    @Test fun noFallback() {
        assertEquals(CodexSubscription.Status.Unavailable, CodexSubscription.check(File("codex")))
        val launch = CodexSubscription.command(File("codex.exe").absoluteFile)
        assertFalse(launch.environment().keys.any { it.uppercase() in setOf("OPENAI_API_KEY","CODEX_API_KEY") })
        assertEquals(ProcessBuilder.Redirect.DISCARD,launch.redirectError())
        assertEquals("stdio://",launch.command().last())
    }

    object SilentServer {
        @JvmStatic fun main(args: Array<String>) {
            println("waiting")
            Thread.sleep(30_000)
        }
    }

    @Test fun timeoutReapsChild() {
        val paths = listOf(SilentServer::class.java, Unit::class.java)
            .joinToString(File.pathSeparator) { File(it.protectionDomain.codeSource.location.toURI()).absolutePath }
        val process = ProcessBuilder(File(System.getProperty("java.home"),"bin/java").absolutePath,
            "-cp", paths, SilentServer::class.java.name).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            assertEquals("waiting", process.inputStream.bufferedReader().readLine())
            assertEquals(CodexSubscription.Status.Unavailable, CodexSubscription.probe(process,50))
            assertFalse(process.isAlive)
        } finally {
            process.destroyForcibly()
        }
    }

    @Test fun optionalNativeRead() {
        val exe = System.getenv("REDUCTION_CODEX_EXE") ?: return
        assertEquals(CodexSubscription.Status.Ready, CodexSubscription.check(File(exe)))
    }
}
