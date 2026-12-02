package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.path

import com.mindtravel.reduction.plugin.standard.cards.privacy.CardExportSource
import com.mindtravel.reduction.plugin.standard.cards.privacy.publicExportSnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PublicExportCommitTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun revalidationAndPublicationSerializeAgainstActualLibraryWrites() {
        val scenarios = JSONArray()
        fun scenario(name: String, execute: (CardRepository, String, File, File, (String, String, JSONObject) -> Unit) -> Unit) {
            val root = temporary.newFolder()
            val cards = testCards(File(root, "library"))
            val id = cards.create("Public/Document", "<html><body><p>ORIGINAL_EXPORT</p></body></html>").value
            val stage = File(root, "staging.bin")
            val published = File(root, "public.bin")
            val rows = JSONArray()
            execute(cards, id, stage, published) { event, state, evidence ->
                rows.put(JSONObject().put("event", event).put("state", state).put("evidence", evidence))
            }
            scenarios.put(JSONObject().put("id", name).put("records", rows))
        }
        for (change in listOf("edit", "revoke")) scenario("$change-before-commit") { cards, id, stage, published, record ->
            val snapshot = cards.publicExportSnapshot(id, { it })
            stage.writeText(snapshot.body)
            record("EC01", "Staged", JSONObject().put("stagedBytes", stage.length()).put("published", published.exists()))
            if (change == "edit") assertTrue(cards.save(id, "CHANGED_BEFORE_COMMIT"))
            else cards.cardTransaction { setSharingPolicy(sharingPolicy().copy(privateRoots = setOf("Public"))) }
            var enteredPublication = false
            val result = runCatching {
                snapshot.publish { enteredPublication = true; Files.move(stage.toPath(), published.toPath()) }
            }
            stage.delete()
            assertTrue("stale export must be rejected", result.isFailure)
            assertFalse(enteredPublication)
            assertFalse(published.exists())
            assertFalse(stage.exists())
            if (change == "edit") assertEquals("CHANGED_BEFORE_COMMIT", cards.read(id))
            else assertTrue(cards.privateForSharing(id))
            record("EC06", "Rejected", JSONObject().put("enteredPublication", enteredPublication)
                .put("published", published.exists()).put("staged", stage.exists()).put("failure", result.exceptionOrNull()!!.message))
        }
        for (change in listOf("edit", "revoke")) scenario("$change-during-commit") { cards, id, stage, published, record ->
            val checked = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val writeAttempted = CountDownLatch(1)
            val writeCommitted = CountDownLatch(1)
            val checkingCommit = AtomicBoolean(false)
            val source = object : CardExportSource by cards {
                override fun requireShareable(name: String) {
                    cards.requireShareable(name)
                    if (checkingCommit.get()) {
                        checked.countDown()
                        check(proceed.await(5, TimeUnit.SECONDS)) { "commit barrier timed out" }
                    }
                }
            }
            val snapshot = source.publicExportSnapshot(id, { it })
            stage.writeText(snapshot.body)
            record("EC01", "Staged", JSONObject().put("stagedBytes", stage.length()).put("published", published.exists()))
            val pool = Executors.newFixedThreadPool(2)
            try {
                checkingCommit.set(true)
                val export = pool.submit<Boolean> {
                    snapshot.publish {
                        assertEquals(snapshot.body, cards.read(id))
                        assertFalse(cards.privateForSharing(id))
                        Files.move(stage.toPath(), published.toPath())
                        true
                    }
                }
                assertTrue(checked.await(5, TimeUnit.SECONDS))
                record("EC02", "Committing", JSONObject().put("finalCheckReached", true).put("published", published.exists()))
                val mutation = pool.submit {
                    writeAttempted.countDown()
                    if (change == "edit") check(cards.save(id, "CHANGED_AFTER_PUBLICATION"))
                    else cards.cardTransaction { setSharingPolicy(sharingPolicy().copy(privateRoots = setOf("Public"))) }
                    writeCommitted.countDown()
                }
                assertTrue(writeAttempted.await(5, TimeUnit.SECONDS))
                assertFalse("a concurrent library write committed between final check and publication", writeCommitted.await(250, TimeUnit.MILLISECONDS))
                assertFalse(published.exists())
                record("EC03", "Committing", JSONObject().put("writerAttempted", true).put("writerCommitted", false).put("published", false))
                proceed.countDown()
                assertTrue(export.get(5, TimeUnit.SECONDS))
                assertEquals(snapshot.body, published.readText())
                assertFalse(stage.exists())
                record("EC04", "Published", JSONObject().put("publicBytes", published.readText()).put("staged", stage.exists()))
                mutation.get(5, TimeUnit.SECONDS)
                assertTrue(writeCommitted.await(1, TimeUnit.SECONDS))
                if (change == "edit") assertEquals("CHANGED_AFTER_PUBLICATION", cards.read(id))
                else assertTrue(cards.privateForSharing(id))
                record("EC05", "Published", JSONObject().put("writerCommitted", true).put("currentBody", cards.read(id))
                    .put("currentPrivate", cards.privateForSharing(id)).put("publishedBody", published.readText()))
            } finally {
                proceed.countDown()
                pool.shutdownNow()
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
            }
        }
        scenario("publication-failure") { cards, id, stage, published, record ->
            val snapshot = cards.publicExportSnapshot(id, { it })
            stage.writeText(snapshot.body)
            record("EC01", "Staged", JSONObject().put("stagedBytes", stage.length()))
            val failure = runCatching {
                snapshot.publish {
                    record("EC02", "Committing", JSONObject().put("currentBody", cards.read(id)))
                    throw IOException("synthetic file publication failure")
                }
            }.exceptionOrNull()
            stage.delete()
            assertTrue(failure is IOException)
            assertFalse(published.exists())
            assertFalse(stage.exists())
            assertEquals(snapshot.body, cards.read(id))
            record("EC07", "Rejected", JSONObject().put("published", false).put("staged", false).put("source", cards.read(id)))
        }
        val trace = File("build/reports/card-public-commit/trace.json")
        requireNotNull(trace.parentFile).mkdirs()
        trace.writeText(JSONObject().put("schema", 1).put("contract", "card-export-commit").put("scenarios", scenarios).toString(2))
        val root = generateSequence(File(".").absoluteFile) { it.parentFile }.first { File(it, "plugin/standard/cards/format/export-commit.md").isFile }
        val outputFile = temporary.newFile("commit-model.txt")
        val process = ProcessBuilder("node", File(root, "dev/checks/integration/application/card-export-commit.mjs").path,
            "--trace", trace.absolutePath).directory(root).redirectErrorStream(true).redirectOutput(outputFile).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            val output = outputFile.readText()
            assertEquals(output, 0, process.exitValue())
            print(output)
        } finally { process.destroyForcibly() }
    }
}
