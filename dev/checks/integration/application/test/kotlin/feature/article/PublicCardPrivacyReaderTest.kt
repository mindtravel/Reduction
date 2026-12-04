package com.mindtravel.reduction.checks.application.feature.article

import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real Markdown/KaTeX reader -> publicCardCopy JSON boundary -> production native projection. */
class PublicCardPrivacyReaderTest {
    @Test fun actualReaderCopiesAuthoredComponentsAndRejectsDetachedPrivateOrStaleTargets() {
        val assets=File(requireNotNull(System.getProperty("reduction.webAssets")))
        val privacy=PublicCardPrivacy.builtIn({ File(assets,it).readText() })
        val requests=AtomicInteger()
        val grants=AtomicInteger()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/copy") { exchange ->
            val raw=exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            requests.incrementAndGet()
            val result=privacy.clipboard(raw) { card -> require(card=="fixture"); grants.incrementAndGet() }
            val bytes=result.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Access-Control-Allow-Origin","*")
            exchange.responseHeaders.add("Content-Type","application/json; charset=utf-8")
            exchange.sendResponseHeaders(200,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val root=generateSequence(assets.absoluteFile) { it.parentFile }.first { File(it,"dev/checks/integration/card-copy-native.mjs").isFile }
            val report=File(System.getProperty("reduction.testEvidence",File(root,"dev/checks/integration/application/build/reports/card-copy").path),"native-reader.json")
            report.parentFile.mkdirs()
            val process=ProcessBuilder("node",File(root,"dev/checks/integration/card-copy-native.mjs").path,
                "http://127.0.0.1:"+server.address.port+"/copy")
                .directory(root).redirectErrorStream(true).redirectOutput(report).start()
            try {
                assertTrue("Native reader copy test timed out",process.waitFor(70,TimeUnit.SECONDS))
                assertEquals(report.readText(),0,process.exitValue())
                assertTrue(requests.get()>=10)
                assertTrue(grants.get()>0)
                print(report.readText())
            } finally { process.destroyForcibly() }
        } finally { server.stop(0) }
    }
}
