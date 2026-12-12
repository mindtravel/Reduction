package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.ApiException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offline contracts for the realtime chain. The loopback WebSocket fixture records the real
 * frames, so the evidence is the event sequence, the surfaced partials and the returned bytes.
 * Edge numbers refer to docs/plugin/standard/voice/doubao-realtime.md.
 */
class DoubaoRealtimeTest {

    /** A turn that can no longer complete must fail the test, never hang the build. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(10)

    @Test
    fun rt01rt04rt06rt09PartialsReplaceAndFinishJoinsTheCompletedSentences() {
        val appends = AtomicInteger()
        val partials = CopyOnWriteArrayList<String>()
        val startedAt = java.util.concurrent.atomic.AtomicLong(0)
        val firstPartialAt = java.util.concurrent.atomic.AtomicLong(0)
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "input_audio_buffer.append" -> when (appends.incrementAndGet()) {
                    1 -> client.send(partial("item_1", "你"))
                    2 -> client.send(partial("item_1", "你好"))
                    3 -> client.send(partial("item_1", "你好呀"))
                }
                "session.close" -> {
                    client.send(completed("item_1", "你好呀。"))
                    client.send(completed("item_2", "再见。"))
                    client.send(event("session.closed"))
                }
            }
        }.use { server ->
            val api = api(server)
            val listen = api.listen(SECRET) {
                if (firstPartialAt.get() == 0L) firstPartialAt.set(System.nanoTime())
                partials += it
            }
            startedAt.set(System.nanoTime())
            repeat(3) { listen.send(frame()) }
            val text = listen.finish()

            // RT01: the pure recognition endpoint with the Doubao key, and no dialog address.
            assertEquals(listOf(TRANSCRIPTION_PATH), server.paths.distinct())
            assertEquals(SECRET, server.requests.single()["x-api-key"])
            val input = server.events("session.create").single()
                .getJSONObject("session").getJSONObject("audio").getJSONObject("input")
            assertEquals("seed-asr-realtime-2.0", input.getJSONObject("transcription").getString("model"))
            assertEquals("server_vad", input.getJSONObject("turn_detection").getString("type"))
            // RT06: every microphone packet is forwarded in order.
            assertEquals(3, server.events("input_audio_buffer.append").size)
            // RT04: partials are the current sentence's whole tentative text, so it is replaced.
            assertEquals(listOf("你", "你好", "你好呀", "你好呀。", "你好呀。再见。"), partials)
            // RT09: the final text is exactly the completed sentences joined.
            assertEquals("你好呀。再见。", text)
            // The first tentative text is surfaced while the user is still speaking: the fixture
            // answers the first packet immediately, so the partial cannot wait for finish or a 1 s timer.
            assertTrue("a partial must have been surfaced", firstPartialAt.get() > 0)
            assertTrue("first partial must arrive within the fixture bound",
                TimeUnit.NANOSECONDS.toMillis(firstPartialAt.get() - startedAt.get()) < 500)
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun rt05CancelSendsNoTextAndClosesTheConnection() {
        val reached = CountDownLatch(1)
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "input_audio_buffer.append" -> {
                    client.send(partial("item_1", "这段不要"))
                    reached.countDown()
                }
                "session.close" -> client.send(event("session.closed"))
            }
        }.use { server ->
            val api = api(server)
            val partials = CopyOnWriteArrayList<String>()
            val listen = api.listen(SECRET) { partials += it }
            listen.send(frame())
            assertTrue(reached.await(2, TimeUnit.SECONDS))
            listen.cancel()
            assertTrue(server.awaitSessionClose())
            assertTrue(partials.none { it.contains("Finished") })
            assertTrue(server.events("conversation.item.input_audio_transcription.completed").isEmpty())
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun rt07DisconnectFailsTheFinishAndRedactsTheKey() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "input_audio_buffer.append" -> client.send(event("error")
                    .put("error", JSONObject().put("message", "bad key $SECRET")))
            }
        }.use { server ->
            val api = api(server)
            val listen = api.listen(SECRET) {}
            listen.send(frame())
            val error = assertThrows(ApiException::class.java) { listen.finish() }
            assertTrue(error.message.orEmpty().contains("bad key"))
            assertFalse(error.message.orEmpty().contains(SECRET))
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun rt02AuthRejectionFailsTheListenAndNeverLogsTheKey() {
        val before = Logs.since(0).second
        DoubaoFixtureServer(
            rejectStatus = 403,
            rejectBody = """{"error":{"message":"[resource_id=seed-asr-realtime-2.0] invalid $SECRET"}}"""
        ).use { server ->
            val error = assertThrows(ApiException::class.java) {
                api(server).listen(SECRET) {}
            }
            val message = error.message.orEmpty()
            assertTrue(message, message.contains("403"))
            assertTrue(message, message.contains("invalid"))
            assertFalse(message, message.contains(SECRET))
            assertTrue(server.awaitConnectionClosed())
        }
        assertFalse(Logs.since(before).first.joinToString("\n").contains(SECRET))
    }

    @Test
    fun rt10rt11SpeakStreamsEachSentenceAndForwardChunksAsTheyArrive() {
        val order = CopyOnWriteArrayList<String>()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> {
                    val text = event.getString("text")
                    if (text.startsWith("第一句")) {
                        client.send(delta(byteArrayOf(1, 2, 3)))
                        client.send(delta(byteArrayOf(4, 5)))
                    } else {
                        client.send(delta(byteArrayOf(6, 7)))
                    }
                    client.send(event("response.done"))
                }
                "session.close" -> client.send(event("session.closed"))
            }
        }.use { server ->
            val api = api(server)
            val spoken = api.speak(SECRET, "zh_female")
            val first = ArrayList<Byte>()
            kotlinx.coroutines.runBlocking {
                val ok = spoken.say("第一句，") { chunk ->
                    order += "chunk"
                    chunk.forEach { first += it }
                    true
                }
                assertTrue(ok)
                assertTrue(spoken.say("第二句。") { order += "chunk"; true })
            }
            spoken.finish()
            assertEquals(listOf<Byte>(1, 2, 3, 4, 5), first)
            assertEquals(3, order.size)
            val commits = server.events("speech_text_buffer.commit")
            assertEquals(listOf("第一句，", "第二句。"), commits.map { it.getString("text") })
            assertEquals(DIALOGUE_PATH, server.paths.single())
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun rt12InterruptCancelsAndLateAudioIsNotForwarded() {
        val late = byteArrayOf(99, 98, 97)
        val spoken = ArrayList<Byte>()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> client.send(delta(byteArrayOf(1, 2)))
                "response.cancel" -> {
                    client.send(delta(late))
                    client.send(event("response.canceled"))
                }
            }
        }.use { server ->
            val api = api(server)
            val speech = api.speak(SECRET, "zh_female")
            val ok = kotlinx.coroutines.runBlocking {
                speech.say("长句") { chunk ->
                    chunk.forEach { spoken += it }
                    speech.interrupt()
                    true
                }
            }
            assertFalse(ok)
            assertEquals(1, server.events("response.cancel").size)
            assertEquals(listOf<Byte>(1, 2), spoken)
            assertFalse(spoken.containsAll(late.toList()))
            speech.cancel()
        }
    }

    private fun api(server: DoubaoFixtureServer, timeoutMillis: Long = 2_000) = DoubaoRealtime(
        transcriptionEndpoint = server.endpoint(TRANSCRIPTION_PATH),
        dialogueEndpoint = server.endpoint(DIALOGUE_PATH),
        timeoutMillis = timeoutMillis
    )

    private fun event(type: String) = JSONObject().put("type", type)

    private fun partial(item: String, text: String) = event("conversation.item.input_audio_transcription.partial")
        .put("item_id", item).put("partial_transcript", text)

    private fun completed(item: String, text: String) = event("conversation.item.input_audio_transcription.completed")
        .put("item_id", item).put("transcript", text)

    private fun delta(bytes: ByteArray) = event("response.output_audio.delta")
        .put("delta", Base64.getEncoder().encodeToString(bytes))

    private fun frame() = ByteArray(640) { (it * 7 % 251).toByte() }

    private companion object {
        const val SECRET = "doubao-fixture-key-never-real"
        const val TRANSCRIPTION_PATH = "/api/v3/speech-to-text/realtime"
        const val DIALOGUE_PATH = "/api/v3/duplex/realtime/dialogue"
    }
}
