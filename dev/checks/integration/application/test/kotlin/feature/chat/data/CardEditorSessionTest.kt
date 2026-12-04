package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.path

import com.mindtravel.reduction.checks.application.testLibrary

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CardEditorSessionTest {
    @Test fun frontendSessionPreservesOfflineDraftsAndUsesRealCardReceipts() {
        val root = Files.createTempDirectory("card-editor-real-store").toFile()
        val first = File(root,"first").apply { mkdirs() }
        val second = File(root,"second").apply { mkdirs() }
        var directory = first
        var cards = CardRepository(testLibrary(directory),File(directory,".cards-render"))
        val lock = Any()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon=true } }
        server.executor = executor
        fun receipt(operation: String, replacement: String? = null): String {
            java.sql.DriverManager.getConnection("jdbc:sqlite:"+File(directory,"personal.sqlite3").absolutePath).use { db ->
                if (replacement != null) db.prepareStatement("UPDATE card_operations SET receipt=? WHERE operation_id=?").use { statement ->
                    statement.setString(1,replacement);statement.setString(2,"editor:"+operation)
                    check(statement.executeUpdate()==1)
                }
                return db.prepareStatement("SELECT receipt FROM card_operations WHERE operation_id=?").use { statement ->
                    statement.setString(1,"editor:"+operation)
                    statement.executeQuery().use { rows -> check(rows.next());rows.getString(1) }
                }
            }
        }
        server.createContext("/") { exchange ->
            try {
                val request = JSONObject(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
                val value = synchronized(lock) {
                    when(request.getString("action")) {
                        "scope" -> cards.cardWriteScope()
                        "snapshot" -> cards.cardEditorSnapshot(request.getString("id"))
                        "submit" -> cards.submitCardWrite(request.getString("raw"))
                        "cards" -> org.json.JSONArray(cards.store.cards().map { row ->
                            JSONObject().put("id",row.id.value).put("path",row.path).put("text",row.document)
                        })
                        "receipt" -> receipt(request.getString("operation"))
                        "replace-receipt" -> receipt(request.getString("operation"),request.getString("raw"))
                        "reopen" -> { cards=CardRepository(testLibrary(directory),File(directory,".cards-render"));true }
                        "switch" -> {
                            directory=if(request.getBoolean("second"))second else first
                            cards=CardRepository(testLibrary(directory),File(directory,".cards-render"));true
                        }
                        else -> error("Unexpected fixture operation")
                    }
                }
                val bytes=JSONObject().put("value",value).toString().toByteArray()
                exchange.sendResponseHeaders(200,bytes.size.toLong());exchange.responseBody.use { it.write(bytes) }
            } catch(error:Throwable) {
                val bytes=JSONObject().put("error",error.toString()).toString().toByteArray()
                exchange.sendResponseHeaders(500,bytes.size.toLong());exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        val web=File(System.getProperty("reduction.webAssets"))
        val project=web.parentFile.parentFile.parentFile
        val script=File(project,"dev/checks/integration/application/card-editor-session-host.mjs")
        val evidence=File("build/reports/card-editor-session").absoluteFile.apply { mkdirs() }
        val process=ProcessBuilder("node",script.absolutePath,"http://127.0.0.1:"+server.address.port,
            File(evidence,"observed.json").absolutePath,File(root,"drafts.json").absolutePath)
            .redirectErrorStream(true).redirectOutput(File(evidence,"node.log")).start()
        try {
            assertTrue("Node integration timed out",process.waitFor(150,TimeUnit.SECONDS))
            assertEquals(File(evidence,"node.log").readText(),0,process.exitValue())
            assertEquals("passed",JSONObject(File(evidence,"observed.json").readText()).getString("status"))
        } finally {
            if(process.isAlive)process.destroyForcibly()
            server.stop(0);executor.shutdownNow()
            root.deleteRecursively()
        }
    }
}
