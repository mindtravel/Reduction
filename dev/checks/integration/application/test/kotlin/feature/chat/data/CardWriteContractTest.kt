package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.CardWriteContract

import com.mindtravel.reduction.checks.application.testLibrary

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.UUID

class CardWriteContractTest {
    @Test fun bothLanguagesExecuteTheSameReceiptCasesAndKeepInvalidRepliesPending() {
        val fixture=File(System.getProperty("reduction.cardWriteReceiptFixtures"))
        val cases=JSONArray(fixture.readText())
        val observations=JSONArray()
        for(index in 0 until cases.length()) {
            val row=cases.getJSONObject(index)
            val action=if(row.isNull("action"))null else row.getString("action")
            val parsed=CardWriteContract.parse(row.getString("raw"),action)
            val kind=CardWriteContract.classify(parsed,action)
            assertEquals(row.getString("id"),row.getString("expected"),kind)
            assertEquals(row.getString("expected")!="unconfirmed",parsed!=null)
            observations.put(JSONObject().put("id",row.getString("id")).put("kind",kind))
        }
        val process=ProcessBuilder("node",System.getProperty("reduction.cardWriteReceiptCheck"),fixture.absolutePath)
            .redirectErrorStream(true).start()
        val output=process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output,0,process.waitFor())
        val js=JSONObject(output)
        assertTrue(js.getInt("invalidReceiptsRetainRequests")>20)
        assertTrue(observations.similar(js.getJSONArray("cases")))
        val evidence=File("build/reports/card-write-contract").apply { mkdirs() }
        File(evidence,"shared-cases.json").writeText(js.put("jvmCases",observations).put("status","passed").toString(2))
    }

    @Test fun repositoryRejectsDamagedCachedReceiptsWithoutRepeatingTheCardMutation() {
        val dir=Files.createTempDirectory("card-receipt-corruption").toFile()
        try {
            val repository=CardRepository(testLibrary(dir),File(dir,".cards-render"))
            val operation=UUID.randomUUID().toString()
            val request=JSONObject().put("scope",repository.cardWriteScope()).put("operationId",operation)
                .put("action","create").put("path","原卡").put("content","原正文").toString()
            val good=repository.submitCardWrite(request)
            val original=JSONObject(good)
            val id=original.getString("cardId")
            val originalBody=requireNotNull(repository.read(id))
            val originalSnapshot=repository.cardEditorSnapshot(id)
            assertTrue(originalBody.contains("原正文"))
            fun replaceReceipt(raw:String) {
                DriverManager.getConnection("jdbc:sqlite:"+File(dir,"personal.sqlite3").absolutePath).use { db ->
                    db.prepareStatement("UPDATE card_operations SET receipt=? WHERE operation_id=?").use { update ->
                        update.setString(1,raw);update.setString(2,"editor:"+operation)
                        assertEquals(1,update.executeUpdate())
                    }
                }
            }
            for(bad in listOf(
                JSONObject(good).put("path",7).toString(),
                JSONObject(good).put("attachmentIds",JSONArray().put(9)).toString(),
                JSONObject(good).put("status","moved").toString(),
                JSONObject(good).put("status","unknown").toString(),
                good + " trailing",
                good.replace("\"status\"", "status"),
                "{"
            )) {
                replaceReceipt(bad)
                assertThrows(IllegalArgumentException::class.java) { repository.submitCardWrite(request) }
                assertEquals(1,repository.store.cards().size)
                assertEquals(originalBody,repository.read(id))
                assertEquals(originalSnapshot,repository.cardEditorSnapshot(id))
                replaceReceipt(good)
                assertEquals(id,JSONObject(repository.submitCardWrite(request)).getString("cardId"))
            }
        } finally { dir.deleteRecursively() }
    }
}
