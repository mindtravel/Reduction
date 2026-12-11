package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.data.files.media.WavEncoder
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.ApiException
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Offline contracts for the Doubao adapter. A real loopback WebSocket server records the frames
 * the adapter sends, so the evidence is the received event sequence, the returned bytes and the
 * fact that the connection closed. DB edge numbers refer to
 * docs/plugin/standard/voice/doubao-realtime.md.
 */
class DoubaoRealtimeAudioTest {

    @Test
    fun db01db03db04TranscribeConnectsStreamsAndCommits() = DoubaoFixtureServer { event, client ->
        when (event.optString("type")) {
            "session.create" -> client.send(event("session.created"))
            "input_audio_buffer.commit" -> {
                client.send(event("conversation.item.input_audio_transcription.partial")
                    .put("transcript", "你好"))
                client.send(event("conversation.item.added"))
                client.send(event("conversation.item.done"))
                client.send(event("input_audio_buffer.committed"))
                client.send(event("conversation.item.input_audio_transcription.completed")
                    .put("transcript", TRANSCRIPT))
            }
        }
    }.use { server ->
        val api = api(server)
        val pcm = pcmBytes(960)

        val text = api.transcribe(SECRET, WavEncoder.pcm16ToWav(pcm, 16_000))

        // DB01: the pure recognition endpoint, one session.create, the independent key.
        val create = server.events("session.create").single()
        val session = create.getJSONObject("session")
        assertEquals("transcription", session.getString("type"))
        val input = session.getJSONObject("audio").getJSONObject("input")
        assertEquals("pcm", input.getJSONObject("format").getString("type"))
        assertEquals(16_000, input.getJSONObject("format").getInt("rate"))
        assertEquals("seed-asr-realtime-2.0",
            input.getJSONObject("transcription").getString("model"))
        assertEquals(TRANSCRIPTION_PATH, server.paths.single())
        assertEquals(SECRET, server.requests.single()["x-api-key"])
        // DB03: the appended bytes are exactly the WAV PCM, in order, 640 bytes per packet.
        assertArrayEquals(pcm, server.appendedAudio())
        assertEquals(3, server.events("input_audio_buffer.append").size)
        // DB04: one commit, the completed transcript, and no response.cancel.
        assertEquals(1, server.events("input_audio_buffer.commit").size)
        assertEquals(TRANSCRIPT, text)
        assertTrue(server.events("response.cancel").isEmpty())
        assertTrue(server.awaitSessionClose())
        assertTrue(server.awaitConnectionClosed())
    }

    @Test
    fun db02AuthRejectionFailsAndNeverLeaksTheKey() {
        val before = Logs.since(0).second
        DoubaoFixtureServer(
            rejectStatus = 401,
            rejectBody = "{\"error\":{\"message\":\"invalid api key $SECRET\"}}"
        ).use { server ->
            val api = api(server)
            val error = assertThrows(ApiException::class.java) {
                api.transcribe(SECRET, WavEncoder.pcm16ToWav(pcmBytes(320), 16_000))
            }
            val message = error.message.orEmpty()
            assertTrue(message, message.contains("401"))
            assertTrue(message, message.contains("invalid api key"))
            assertFalse(message, message.contains(SECRET))
            assertEquals(SECRET, server.requests.single()["x-api-key"])
            assertTrue(server.awaitConnectionClosed())
        }
        val lines = Logs.since(before).first.joinToString("\n")
        assertFalse("the credential must not reach the running log", lines.contains(SECRET))
    }

    @Test
    fun db02ForbiddenHandshakeSurfacesTheServerReason() {
        DoubaoFixtureServer(
            rejectStatus = 403,
            rejectBody = "{\"error\":{\"message\":\"[resource_id=seed-asr-realtime-2.0] requested resource not granted\"}}"
        ).use { server ->
            val api = api(server)
            val error = assertThrows(ApiException::class.java) {
                api.transcribe(SECRET, WavEncoder.pcm16ToWav(pcmBytes(320), 16_000))
            }
            val message = error.message.orEmpty()
            assertTrue(message, message.contains("403"))
            assertTrue(message, message.contains("requested resource not granted"))
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun db02ServerErrorEventFailsWithItsReason() = DoubaoFixtureServer { _, client ->
        client.send(event("error").put("error", JSONObject().put("message", "quota exhausted")))
    }.use { server ->
        val api = api(server)
        val error = assertThrows(ApiException::class.java) {
            api.synthesize(SECRET, "你好", "voice")
        }
        assertTrue(error.message.orEmpty().contains("quota exhausted"))
        assertTrue(server.awaitConnectionClosed())
    }

    @Test
    fun db05CancelBeforeCommitSendsNoCommitAndNoText() {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pacer = DoubaoRealtimeAudio.Pacer { index ->
            if (index == 1) {
                reached.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
        }
        DoubaoFixtureServer { event, client ->
            if (event.optString("type") == "session.create") client.send(event("session.created"))
        }.use { server ->
            val api = api(server, pacer = pacer)
            val pool = Executors.newSingleThreadExecutor()
            try {
                val future = pool.submit<String> {
                    api.transcribe(SECRET, WavEncoder.pcm16ToWav(pcmBytes(2_000), 16_000))
                }
                assertTrue(reached.await(2, TimeUnit.SECONDS))
                api.cancel()
                release.countDown()
                val thrown = assertThrows(ExecutionException::class.java) {
                    future.get(5, TimeUnit.SECONDS)
                }
                assertTrue(thrown.cause is ApiException)
                assertTrue(server.events("input_audio_buffer.commit").isEmpty())
                assertTrue(server.events("conversation.item.input_audio_transcription.completed").isEmpty())
                assertTrue(server.awaitSessionClose())
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun db06db07SynthesizeSendsCommitTextAndReturnsDeltasUntilResponseDone() {
        val first = byteArrayOf(0, 1, 2, 3, 4, 5)
        val second = byteArrayOf(6, 7, 8, 9)
        val afterOutputDone = byteArrayOf(20, 21)
        var spoken: String? = null
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> {
                    spoken = event.getString("text")
                    client.send(delta(first))
                    client.send(delta(second))
                    client.send(event("response.output_audio.done"))
                    client.send(delta(afterOutputDone))
                    client.send(event("response.done"))
                }
            }
        }.use { server ->
            val api = api(server)

            val audio = api.synthesize(SECRET, "把这句话念出来", "zh_female")

            // DB06: input_audio_mute.commit then speech_text_buffer.commit with the exact text.
            val mute = server.received.indexOfFirst { it.optString("type") == "input_audio_mute.commit" }
            val commit = server.received.indexOfFirst { it.optString("type") == "speech_text_buffer.commit" }
            assertTrue("mute must come before the spoken text", mute in 0 until commit)
            assertEquals("把这句话念出来", spoken)
            assertEquals(DIALOGUE_PATH, server.paths.single())
            assertTrue(server.events("speech_text_buffer.replacement.append").isEmpty())
            assertTrue(server.events("speech_text_buffer.replacement.commit").isEmpty())
            // DB07: still returns only after response.done, including chunks after output_audio.done.
            assertArrayEquals(first + second + afterOutputDone, audio)
            assertFalse(audio.take(4).toByteArray().contentEquals("RIFF".toByteArray()))
            assertTrue(server.awaitSessionClose())
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun db08InterruptCancelsAndLateAudioNeverEntersTheResult() {
        val first = byteArrayOf(10, 11, 12, 13)
        val late = byteArrayOf(99, 98, 97, 96)
        val firstChunk = CountDownLatch(1)
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "speech_text_buffer.commit" -> client.send(delta(first))
                "response.cancel" -> {
                    client.send(delta(late))
                    client.send(event("response.canceled"))
                }
            }
        }.use { server ->
            val api = api(server, onAudioChunk = { firstChunk.countDown() })
            val pool = Executors.newSingleThreadExecutor()
            try {
                val future = pool.submit<ByteArray> { api.synthesize(SECRET, "长句", "voice") }
                assertTrue(firstChunk.await(2, TimeUnit.SECONDS))
                api.interrupt()
                val audio = future.get(5, TimeUnit.SECONDS)
                assertArrayEquals(first, audio)
                assertEquals(1, server.events("response.cancel").size)
                assertTrue(server.sentEvents("response.output_audio.delta").any {
                    Base64.getDecoder().decode(it.getString("delta")).contentEquals(late)
                })
                assertFalse(audio.contentEquals(first + late))
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun db09TranscriptionFailureAndSilentServerFailTheCall() {
        for (type in listOf("conversation.item.input_audio_transcription.failed", "session.failed")) {
            DoubaoFixtureServer { event, client ->
                when (event.optString("type")) {
                    "session.create" -> client.send(event("session.created"))
                    "input_audio_buffer.commit" -> client.send(event(type)
                        .put("error", JSONObject().put("message", "audio rejected")))
                }
            }.use { server ->
                val api = api(server)
                val error = assertThrows(ApiException::class.java) {
                    api.transcribe(SECRET, WavEncoder.pcm16ToWav(pcmBytes(320), 16_000))
                }
                assertTrue(error.message.orEmpty().contains("audio rejected"))
            }
        }

        DoubaoFixtureServer().use { server ->
            val api = api(server, timeoutMillis = 300)
            val error = assertThrows(ApiException::class.java) {
                api.transcribe(SECRET, WavEncoder.pcm16ToWav(pcmBytes(320), 16_000))
            }
            assertTrue(error.message.orEmpty().contains("超时"))
            assertTrue(server.awaitSessionClose())
            assertTrue(server.awaitConnectionClosed())
        }
    }

    @Test
    fun db11SynthesisFailureFailsWithTheServerReason() = DoubaoFixtureServer { event, client ->
        when (event.optString("type")) {
            "session.create" -> client.send(event("session.created"))
            "speech_text_buffer.commit" -> client.send(event("session.failed")
                .put("error", JSONObject().put("message", "voice unavailable")))
        }
    }.use { server ->
        val api = api(server)
        val error = assertThrows(ApiException::class.java) { api.synthesize(SECRET, "你好", "voice") }
        assertTrue(error.message.orEmpty().contains("voice unavailable"))
        assertTrue(server.awaitSessionClose())
        assertTrue(server.awaitConnectionClosed())
    }

    @Test
    fun db10SessionCloseIsSentAndTheReadThreadEnds() = DoubaoFixtureServer { event, client ->
        when (event.optString("type")) {
            "session.create" -> client.send(event("session.created"))
            "speech_text_buffer.commit" -> client.send(event("response.done"))
        }
    }.use { server ->
        val api = api(server)
        api.synthesize(SECRET, "再见", "voice")
        assertEquals(1, server.events("session.close").size)
        assertTrue(server.awaitSessionClose())
        assertTrue(server.awaitConnectionClosed())
    }

    @Test
    fun rejectsWavThatIsNotSixteenBitPcm() = DoubaoFixtureServer().use { server ->
        val api = api(server)
        val wav = WavEncoder.pcm16ToWav(pcmBytes(320), 16_000)
        wav[34] = 8
        wav[35] = 0
        val error = assertThrows(ApiException::class.java) { api.transcribe(SECRET, wav) }
        assertTrue(error.message.orEmpty().contains("16-bit"))
        assertTrue("a rejected WAV must not open a socket", server.requests.isEmpty())
    }

    @Test
    fun rejectsWavThatIsNotSixteenKilohertzMono() = DoubaoFixtureServer().use { server ->
        val api = api(server)
        val wrongRate = assertThrows(ApiException::class.java) {
            api.transcribe(SECRET, WavEncoder.pcm16ToWav(pcmBytes(320), 8_000))
        }
        assertTrue(wrongRate.message.orEmpty().contains("16 kHz"))
        assertTrue("a rejected WAV must not open a socket", server.requests.isEmpty())
    }

    @Test
    fun blankSpeechIsRejectedBeforeAnyConnection() = DoubaoFixtureServer().use { server ->
        val api = api(server)
        assertThrows(ApiException::class.java) { api.synthesize(SECRET, "   ", "voice") }
        assertTrue(server.requests.isEmpty())
    }

    private fun api(
        server: DoubaoFixtureServer,
        timeoutMillis: Long = DoubaoRealtimeAudio.DEFAULT_TIMEOUT_MILLIS,
        pacer: DoubaoRealtimeAudio.Pacer = DoubaoRealtimeAudio.Pacer { },
        onAudioChunk: (ByteArray) -> Unit = {}
    ) = DoubaoRealtimeAudio(
        transcriptionEndpoint = server.endpoint(TRANSCRIPTION_PATH),
        dialogueEndpoint = server.endpoint(DIALOGUE_PATH),
        timeoutMillis = timeoutMillis,
        pacer = pacer,
        onAudioChunk = onAudioChunk
    )

    private fun event(type: String) = JSONObject().put("type", type)

    private fun delta(bytes: ByteArray) = event("response.output_audio.delta")
        .put("delta", Base64.getEncoder().encodeToString(bytes))

    private fun pcmBytes(samples: Int) = ByteArray(samples * 2) { (it * 7 % 251).toByte() }

    private companion object {
        const val SECRET = "doubao-fixture-key-never-real"
        const val TRANSCRIPT = "你好，豆包"
        const val TRANSCRIPTION_PATH = "/api/v3/speech-to-text/realtime"
        const val DIALOGUE_PATH = "/api/v3/duplex/realtime/dialogue"
    }
}
