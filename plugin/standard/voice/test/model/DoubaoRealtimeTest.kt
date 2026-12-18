package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.plugin.standard.voice.DoubaoSpeech
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
        val partials = CopyOnWriteArrayList<Pair<String, String>>()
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
            val listen = api.listen(SECRET) { finalized, tentative ->
                if (firstPartialAt.get() == 0L) firstPartialAt.set(System.nanoTime())
                partials += finalized to tentative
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
            // RT04: the tentative sentence replaces the previous version, with no finalized prefix yet.
            assertEquals(listOf(
                "" to "你", "" to "你好", "" to "你好呀",
                // RT05: completion moves the sentence into the prefix and clears the tentative sentence.
                "你好呀。" to "", "你好呀。再见。" to ""
            ), partials)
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
    fun rt17ACompletedSentenceIsHeldWhileTheNextSentenceIsRewritten() {
        val appends = AtomicInteger()
        val partials = CopyOnWriteArrayList<Pair<String, String>>()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "input_audio_buffer.append" -> when (appends.incrementAndGet()) {
                    1 -> client.send(partial("item_1", "我们讨论"))
                    2 -> client.send(partial("item_1", "我们讨论报销"))
                    3 -> client.send(completed("item_1", "我们讨论报销单。"))
                    4 -> client.send(partial("item_2", "下一"))
                    5 -> client.send(partial("item_2", "下一句"))
                }
                "session.close" -> {
                    client.send(completed("item_2", "下一句。"))
                    client.send(event("session.closed"))
                }
            }
        }.use { server ->
            val listen = api(server).listen(SECRET) { finalized, tentative -> partials += finalized to tentative }
            repeat(5) { listen.send(frame()) }
            assertEquals("我们讨论报销单。下一句。", listen.finish())
            assertEquals(listOf(
                "" to "我们讨论",
                "" to "我们讨论报销",
                "我们讨论报销单。" to "",
                "我们讨论报销单。" to "下一",
                "我们讨论报销单。" to "下一句",
                "我们讨论报销单。下一句。" to ""
            ), partials)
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
            val partials = CopyOnWriteArrayList<Pair<String, String>>()
            val listen = api.listen(SECRET) { finalized, tentative -> partials += finalized to tentative }
            listen.send(frame())
            assertTrue(reached.await(2, TimeUnit.SECONDS))
            listen.cancel()
            assertTrue(server.awaitSessionClose())
            assertTrue(partials.none { it.second.contains("Finished") })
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
            val listen = api.listen(SECRET) { _, _ -> }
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
            // The connection opens behind the key press, so a refusal is reported when the utterance ends.
            val listen = api(server).listen(SECRET) { _, _ -> }
            val error = assertThrows(ApiException::class.java) { listen.finish() }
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

    @Test
    fun spk09InterruptWithNoServerReplyFailsWithinTheConnectionDeadline() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> client.send(delta(byteArrayOf(1, 2)))
                // response.cancel: deliberately no reply at all.
            }
        }.use { server ->
            val speech = api(server).speak(SECRET, "zh_female")
            val started = System.nanoTime()
            val error = runCatching {
                runBlocking { speech.say("长句") { speech.interrupt(); true } }
            }.exceptionOrNull()
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("a silent provider after an interrupt must fail, not hang: $error",
                error is ApiException)
            assertTrue(error!!.message.orEmpty().contains("超时"))
            assertTrue("it must end near the connection deadline, took ${elapsed}ms", elapsed < 5_000)
            speech.cancel()
            assertTrue(speech.awaitReaderStopped())
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun spk07InterruptAndConnectionLossAtOnceReturnsInterruptedAndEndsTheReader() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> client.send(delta(byteArrayOf(1, 2)))
                "response.cancel" -> client.close()
            }
        }.use { server ->
            val speech = api(server).speak(SECRET, "zh_female")
            val ok = runBlocking {
                speech.say("长句") { speech.interrupt(); true }
            }
            assertFalse("a stop with a dropped socket is still a stop", ok)
            assertTrue(speech.awaitReaderStopped())
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun spk06InterruptThenResponseDoneReturnsInterruptedAndDropsTheLateAudio() {
        val spoken = ArrayList<Byte>()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> client.send(delta(byteArrayOf(1, 2)))
                "response.cancel" -> {
                    client.send(delta(byteArrayOf(9, 9)))
                    client.send(event("response.done"))
                }
            }
        }.use { server ->
            val speech = api(server).speak(SECRET, "zh_female")
            val ok = runBlocking {
                speech.say("长句") { chunk -> chunk.forEach { spoken += it }; speech.interrupt(); true }
            }
            assertFalse(ok)
            assertEquals(listOf<Byte>(1, 2), spoken)
            speech.cancel()
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun spk04ResponseDoneAlreadyDeliveredIsNotUndoneByALaterInterrupt() {
        val spoken = ArrayList<Byte>()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> {
                    client.send(delta(byteArrayOf(1, 2)))
                    client.send(event("response.done"))
                }
            }
        }.use { server ->
            val speech = api(server).speak(SECRET, "zh_female")
            val ok = runBlocking {
                speech.say("长句") { chunk -> chunk.forEach { spoken += it }; true }
            }
            assertTrue("the provider finished before the interrupt, so the sentence is done", ok)
            speech.interrupt()
            assertEquals(listOf<Byte>(1, 2), spoken)
            speech.finish()
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun spk11SecondSentenceIsNotAffectedByTheFirstSentencesLateEvents() {
        val spoken = ArrayList<Byte>()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> if (event.getString("text").startsWith("第一")) {
                    client.send(delta(byteArrayOf(1, 2)))
                } else {
                    client.send(delta(byteArrayOf(3, 4)))
                    client.send(event("response.done"))
                }
                "response.cancel" -> {
                    client.send(delta(byteArrayOf(9, 9)))
                    client.send(event("response.canceled"))
                }
            }
        }.use { server ->
            val speech = api(server).speak(SECRET, "zh_female")
            val first = runBlocking {
                speech.say("第一句") { chunk -> chunk.forEach { spoken += it }; speech.interrupt(); true }
            }
            assertFalse(first)
            val second = runBlocking {
                speech.say("第二句") { chunk -> chunk.forEach { spoken += it }; true }
            }
            assertTrue(second)
            assertEquals(listOf<Byte>(1, 2, 3, 4), spoken)
            speech.finish()
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun listenFinishWithoutAFinalReplyFailsWithinTheConnectionDeadline() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "input_audio_buffer.append" -> client.send(partial("item_1", "半句"))
                // session.close: deliberately no final reply.
            }
        }.use { server ->
            val listen = api(server).listen(SECRET) { _, _ -> }
            listen.send(frame())
            val started = System.nanoTime()
            val error = runCatching { listen.finish() }.exceptionOrNull()
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("a release with no final must fail, not hang: $error", error is ApiException)
            assertTrue(error!!.message.orEmpty().contains("超时"))
            assertTrue("it must end near the connection deadline, took ${elapsed}ms", elapsed < 5_000)
            assertTrue(listen.awaitReaderStopped())
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun listenMidwayDisconnectDiscardsTheTentativeText() {
        val partialShown = CountDownLatch(1)
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "input_audio_buffer.append" -> {
                    client.send(partial("item_1", "半句"))
                    client.close()
                }
            }
        }.use { server ->
            val partials = CopyOnWriteArrayList<Pair<String, String>>()
            val listen = api(server).listen(SECRET) { finalized, tentative ->
                partials += finalized to tentative
                partialShown.countDown()
            }
            listen.send(frame())
            assertTrue("the tentative text is shown before the drop", partialShown.await(3, TimeUnit.SECONDS))
            val error = runCatching { listen.finish() }.exceptionOrNull()
            assertTrue("an unfinished utterance must not be handed over: $error", error is ApiException)
            assertTrue(partials.none { it.second.contains("半句完成") })
            assertTrue(listen.awaitReaderStopped())
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun listenCancelWhileFinalizingKeepsItCancelledAndDropsTheFinalText() {
        val releaseFinal = CountDownLatch(1)
        var answered = false
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "input_audio_buffer.append" -> client.send(partial("item_1", "半句"))
                "session.close" -> if (!answered) {
                    answered = true
                    releaseFinal.await(5, TimeUnit.SECONDS)
                    client.send(completed("item_1", "半句完成。"))
                    client.send(event("session.closed"))
                }
            }
        }.use { server ->
            val partials = CopyOnWriteArrayList<Pair<String, String>>()
            val listen = api(server).listen(SECRET) { finalized, tentative -> partials += finalized to tentative }
            listen.send(frame())
            val result = AtomicReference<Any?>()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val task = executor.submit {
                    runCatching { listen.finish() }
                        .onSuccess { result.set(it) }
                        .onFailure { result.set(it) }
                }
                assertTrue("finish reached the provider", server.awaitSessionClose())
                listen.cancel()
                releaseFinal.countDown()
                task.get(5, TimeUnit.SECONDS)
                val outcome = result.get()
                assertTrue("a release cancelled mid-finalization must not hand out text: $outcome",
                    outcome is ApiException)
                assertTrue((outcome as ApiException).message.orEmpty().contains("已取消"))
                assertTrue(partials.none { it.second.contains("半句完成") })
                assertTrue(listen.awaitReaderStopped())
                assertTrue(server.awaitConnectionClosed())
            } finally {
                releaseFinal.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun replyStreamerStopCancelsTheRealSpeakReaderAndClosesTheSocket() {
        val committed = CountDownLatch(1)
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> {
                    client.send(delta(byteArrayOf(1, 2)))
                    committed.countDown()
                }
                // response.cancel / session.close: the client tears the socket down.
            }
        }.use { server ->
            val speech = DoubaoSpeech(DoubaoRealtime(
                transcriptionEndpoint = server.endpoint(TRANSCRIPTION_PATH),
                dialogueEndpoint = server.endpoint(DIALOGUE_PATH),
                timeoutMillis = 2_000), { SECRET }, { "zh_female" })
            val directory = Files.createTempDirectory("doubao-speak-stop").toFile()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val streamer = ReplyStreamer(
                TtsSynthesizer(object : AudioGateway {
                    override fun transcribe(apiKey: String, wav: ByteArray) = ""
                    override fun synthesize(apiKey: String, text: String, voice: String): ByteArray =
                        throw AssertionError("the realtime chain must not synthesize whole sentences")
                }, TtsCache(directory)),
                object : SpeechOutput {
                    override fun start(onStart: () -> Unit, onDone: () -> Unit) = 1L
                    override suspend fun send(pcm: ByteArray, token: Long) = true
                    override fun finish(token: Long) = Unit
                    override fun stop() = Unit
                },
                scope, streaming = speech, streamingActive = { true }
            )
            try {
                streamer.start(SECRET, "zh_female", object : ReplyStreamer.Events {
                    override fun onStart() = Unit
                    override fun onDone() = Unit
                    override fun onError(message: String) = Unit
                })
                streamer.push("一句很长的话。")
                assertTrue("the sentence reached the provider", committed.await(3, TimeUnit.SECONDS))
                val speak = speech.currentSession()
                assertNotNull("the real speak session is running", speak)
                streamer.stop()
                assertTrue("the reader thread exited", speak!!.awaitReaderStopped(3_000))
                assertTrue("the socket was closed", server.awaitConnectionClosed(3_000))
            } finally {
                streamer.stop()
                scope.cancel()
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun speechBeforeTheConnectionIsReadyIsKeptAndSentFirstInOrder() {
        val release = java.util.concurrent.CountDownLatch(1)
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> { release.await(); client.send(event("session.created")) }
                "session.close" -> { client.send(completed("item_1", "开头没有丢。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            val began = System.nanoTime()
            val listen = api(server).listen(SECRET) { _, _ -> }
            val waited = (System.nanoTime() - began) / 1_000_000
            assertTrue("the key press must not wait for the handshake: $waited ms", waited < 300)
            val frames = (0 until 5).map { index -> ByteArray(640) { index.toByte() } }
            frames.take(3).forEach(listen::send)
            assertEquals("nothing can be sent before the session exists", 0, server.events("input_audio_buffer.append").size)
            release.countDown()
            frames.drop(3).forEach(listen::send)
            assertEquals("开头没有丢。", listen.finish())
            assertArrayEquals("every frame, opening ones first", frames.reduce { all, next -> all + next }, server.appendedAudio())
        }
    }

    @Test
    fun aPreparedConnectionIsUsedByTheNextPressWithoutAnotherHandshake() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "session.close" -> { client.send(completed("item_1", "好。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            val api = api(server)
            api.prewarm(SECRET)
            val deadline = System.nanoTime() + 2_000_000_000L
            while (server.events("session.create").isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            Thread.sleep(50)
            val listen = api.listen(SECRET) { _, _ -> }
            listen.send(frame())
            assertEquals("好。", listen.finish())
            assertEquals("the press reused the prepared connection", 1, server.requests.size)
            assertArrayEquals(frame(), server.appendedAudio())
        }
    }

    @Test
    fun aPreparedConnectionTheServiceClosedIsThrownAwayAndThePressOpensItsOwn() {
        val connections = AtomicInteger()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> {
                    client.send(event("session.created"))
                    if (connections.incrementAndGet() == 1) client.close()
                }
                "session.close" -> { client.send(completed("item_1", "换了一条。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            val api = api(server)
            api.prewarm(SECRET)
            val deadline = System.nanoTime() + 2_000_000_000L
            while (connections.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10)
            Thread.sleep(200)
            val listen = api.listen(SECRET) { _, _ -> }
            listen.send(frame())
            assertEquals("换了一条。", listen.finish())
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun aPreparedConnectionWithAQueuedErrorIsThrownAwayAndThePressOpensItsOwn() {
        val connections = AtomicInteger()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> {
                    client.send(event("session.created"))
                    // The service reports the spare's end while nobody reads it, but keeps the socket open.
                    if (connections.incrementAndGet() == 1)
                        client.send(event("error").put("error", JSONObject().put("message", "session idle")))
                }
                "session.close" -> { client.send(completed("item_1", "新连接。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            val api = api(server)
            api.prewarm(SECRET)
            val deadline = System.nanoTime() + 2_000_000_000L
            while (server.sentEvents("error").isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            Thread.sleep(100)
            val listen = api.listen(SECRET) { _, _ -> }
            assertFalse("the press must not inherit the queued error", listen.usedSpare)
            assertEquals("error", listen.spareDiscarded)
            assertNotNull(listen.spareAgeMillis)
            listen.send(frame())
            assertEquals("新连接。", listen.finish())
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun aHealthyPreparedConnectionIsReportedAsUsed() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "session.close" -> { client.send(completed("item_1", "好。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            val api = api(server)
            api.prewarm(SECRET)
            val deadline = System.nanoTime() + 2_000_000_000L
            while (server.events("session.create").isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            Thread.sleep(50)
            val listen = api.listen(SECRET) { _, _ -> }
            assertTrue(listen.usedSpare)
            assertEquals(null, listen.spareDiscarded)
            listen.send(frame())
            assertEquals("好。", listen.finish())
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
