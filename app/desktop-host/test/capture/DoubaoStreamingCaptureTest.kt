package com.mindtravel.reduction.app.desktophost.capture

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.runtimeadapter.span
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureOwner
import com.mindtravel.reduction.plugin.device.desktopcapture.CapturePurpose
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureRecording
import com.mindtravel.reduction.plugin.standard.voice.model.DoubaoFixtureServer
import com.mindtravel.reduction.plugin.standard.voice.model.DoubaoRealtime
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Release-side contract of the desktop realtime listen chain against the loopback Doubao fixture:
 * every outcome writes `capture.transcription`, failures also `capture.transcription.failed`.
 */
class DoubaoStreamingCaptureTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(20)

    private val finals = CopyOnWriteArrayList<String>()
    private val errors = CopyOnWriteArrayList<String>()

    @Test
    fun aRecognizedUtteranceIsDeliveredAndRecordedOk() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "session.close" -> { client.send(completed("好的。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            withTrace { log, span ->
                press(capture(server), span)
                assertEquals(listOf("好的。"), finals)
                assertTrue(errors.isEmpty())
                val row = transcription(log, span)
                assertEquals("ok", row.getString("status"))
                assertEquals(3, row.getInt("textLength"))
                assertEquals("", row.getString("text"))
                assertFalse(row.getBoolean("spare"))
                assertTrue(failures(log, span).isEmpty())
            }
        }
    }

    @Test
    fun nothingRecognizedIsRecordedEmptyAndReported() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "session.close" -> client.send(event("session.closed"))
            }
        }.use { server ->
            withTrace { log, span ->
                press(capture(server), span)
                assertTrue(finals.isEmpty())
                assertEquals(listOf("没有识别到文字"), errors)
                assertEquals("empty", transcription(log, span).getString("status"))
                assertEquals("an empty result is not retried", 1, server.events("session.close").size)
                assertTrue(failures(log, span).isEmpty())
            }
        }
    }

    @Test
    fun aProviderErrorIsReportedAndRecordedWithItsStage() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "session.close" -> client.send(event("error").put("error", JSONObject().put("message", "quota exceeded")))
            }
        }.use { server ->
            withTrace { log, span ->
                press(capture(server), span)
                assertTrue(finals.isEmpty())
                assertEquals(1, errors.size)
                assertTrue(errors.single(), errors.single().contains("quota exceeded"))
                val row = transcription(log, span)
                assertEquals("failed", row.getString("status"))
                assertEquals("finish", row.getString("stage"))
                assertTrue(row.getString("message").contains("quota exceeded"))
                val failed = failures(log, span).single()
                assertEquals("finish", failed.getString("stage"))
                assertEquals(SUBMISSION, failed.getString("submissionId"))
            }
        }
    }

    @Test
    fun aPreparedConnectionThatFailsMidRecognitionIsRetriedOnceFromTheSavedRecording() {
        val connections = java.util.concurrent.atomic.AtomicInteger()
        val clients = java.util.concurrent.ConcurrentHashMap<DoubaoFixtureServer.Client, Int>()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> { clients[client] = connections.incrementAndGet(); client.send(event("session.created")) }
                "session.close" ->
                    if (clients[client] == 1) client.send(event("error").put("error", JSONObject().put("message", "session expired")))
                    else { client.send(completed("重来一次。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            withTrace { log, span ->
                val harness = capture(server)
                prewarm(harness.realtime, server)
                press(harness, span, audio = wav(5))
                assertEquals(listOf("重来一次。"), finals)
                assertTrue("the user is not told about the stale connection: $errors", errors.isEmpty())
                assertEquals("prepared connection, then exactly one retry", 2, server.events("session.close").size)
                // The retry sends the whole saved recording, not only what reached the stale connection.
                val retried = server.events("input_audio_buffer.append").size - 3
                assertEquals(5, retried)
                val row = transcription(log, span)
                assertEquals("ok", row.getString("status"))
                assertTrue(row.getBoolean("spare"))
                assertTrue(row.getBoolean("retried"))
                assertEquals("finish", row.getJSONObject("firstFailure").getString("stage"))
                assertTrue(failures(log, span).isEmpty())
            }
        }
    }

    @Test
    fun sentencesFinalizedBeforeTheFailureAreNotDuplicatedByTheWholeRecordingRetry() {
        val connections = java.util.concurrent.atomic.AtomicInteger()
        val clients = java.util.concurrent.ConcurrentHashMap<DoubaoFixtureServer.Client, Int>()
        val appends = java.util.concurrent.atomic.AtomicInteger()
        DoubaoFixtureServer { event, client ->
            val first = clients[client] == 1
            when (event.optString("type")) {
                "session.create" -> { clients[client] = connections.incrementAndGet(); client.send(event("session.created")) }
                "input_audio_buffer.append" -> if (first && appends.incrementAndGet() == 1) client.send(completed("前半句。"))
                "session.close" ->
                    if (first) client.send(event("error").put("error", JSONObject().put("message", "session expired")))
                    else { client.send(completed("前半句。后半句。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            withTrace { log, span ->
                val harness = capture(server)
                prewarm(harness.realtime, server)
                press(harness, span, audio = wav(4))
                // The protocol gives finalized sentences no audio times, so the whole recording is
                // recognized again and its text replaces, never extends, what the stale connection had.
                assertEquals(listOf("前半句。后半句。"), finals)
                assertTrue(errors.isEmpty())
                assertEquals(4, server.events("input_audio_buffer.append").size - 3)
                assertTrue(transcription(log, span).getBoolean("retried"))
            }
        }
    }

    @Test
    fun aStreamThatBreaksMidSpeechOnANewConnectionIsRecognizedAgainAtRelease() {
        val connections = java.util.concurrent.atomic.AtomicInteger()
        val clients = java.util.concurrent.ConcurrentHashMap<DoubaoFixtureServer.Client, Int>()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> { clients[client] = connections.incrementAndGet(); client.send(event("session.created")) }
                "input_audio_buffer.append" -> if (clients[client] == 1) client.close()
                "session.close" -> { client.send(completed("断了也不用重说。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            withTrace { log, span ->
                val harness = capture(server)
                harness.voice.open("owner", CaptureOwner.Page, CAPTURE, CapturePurpose.Dictation)
                harness.sink!!.invoke(frame())
                Thread.sleep(300)
                repeat(3) { harness.sink!!.invoke(frame()) }
                assertTrue("no error while the user is still speaking: $errors", errors.isEmpty())
                harness.voice.finish(CAPTURE, SUBMISSION, span.traceId, CapturePurpose.Dictation, span, wav(4))
                assertEquals(listOf("断了也不用重说。"), finals)
                assertTrue(errors.isEmpty())
                val row = transcription(log, span)
                assertFalse(row.getBoolean("spare"))
                assertTrue(row.getBoolean("retried"))
                assertEquals("stream", row.getJSONObject("firstFailure").getString("stage"))
            }
        }
    }

    @Test
    fun aConnectionThatNeverOpensIsRecognizedAgainAtRelease() {
        val connections = java.util.concurrent.atomic.AtomicInteger()
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" ->
                    if (connections.incrementAndGet() == 1)
                        client.send(event("session.failed").put("error", JSONObject().put("message", "busy")))
                    else client.send(event("session.created"))
                "session.close" -> { client.send(completed("第二条连上了。")); client.send(event("session.closed")) }
            }
        }.use { server ->
            withTrace { log, span ->
                press(capture(server), span, audio = wav(3))
                assertEquals(listOf("第二条连上了。"), finals)
                assertTrue(errors.isEmpty())
                val row = transcription(log, span)
                assertTrue(row.getBoolean("retried"))
                assertEquals("open", row.getJSONObject("firstFailure").getString("stage"))
                assertEquals(1, server.events("session.close").size)
            }
        }
    }

    @Test
    fun aRetryThatAlsoFailsIsReportedAndRecordedFailed() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "session.close" -> client.send(event("error").put("error", JSONObject().put("message", "service down")))
            }
        }.use { server ->
            withTrace { log, span ->
                val harness = capture(server)
                prewarm(harness.realtime, server)
                press(harness, span, audio = wav(2))
                assertTrue(finals.isEmpty())
                assertEquals(1, errors.size)
                assertTrue(errors.single().contains("service down"))
                assertEquals("never more than one retry", 2, server.events("session.close").size)
                val row = transcription(log, span)
                assertEquals("failed", row.getString("status"))
                assertEquals("retry", row.getString("stage"))
                assertTrue(row.getBoolean("retried"))
                assertEquals("retry", failures(log, span).single().getString("stage"))
            }
        }
    }

    @Test
    fun anEmptyResultOnAPreparedConnectionIsNotRetried() {
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(event("session.created"))
                "session.close" -> client.send(event("session.closed"))
            }
        }.use { server ->
            withTrace { log, span ->
                val harness = capture(server)
                prewarm(harness.realtime, server)
                press(harness, span, audio = wav(2))
                assertEquals(listOf("没有识别到文字"), errors)
                val row = transcription(log, span)
                assertEquals("empty", row.getString("status"))
                assertFalse(row.getBoolean("retried"))
                assertEquals("no retry connection", 1, server.events("session.close").size)
            }
        }
    }

    private fun prewarm(realtime: DoubaoRealtime, server: DoubaoFixtureServer) {
        realtime.prewarm(SECRET)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (server.events("session.create").isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
        Thread.sleep(100)
    }

    /** A 16 kHz mono PCM16 WAV of [frames] 20 ms frames, as the capture process writes it. */
    private fun wav(frames: Int): ByteArray {
        val pcm = ByteArray(640 * frames) { (it % 97).toByte() }
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size)
        return header.array() + pcm
    }

    // ---- fixture plumbing ----

    private fun api(server: DoubaoFixtureServer) = DoubaoRealtime(
        transcriptionEndpoint = server.endpoint(PATH), dialogueEndpoint = server.endpoint(PATH), timeoutMillis = 2_000)

    private fun capture(server: DoubaoFixtureServer, realtime: DoubaoRealtime = api(server)) = Harness(realtime)

    private inner class Harness(val realtime: DoubaoRealtime) {
        var sink: ((ByteArray) -> Unit)? = null
        val voice = DoubaoStreamingCapture(
            realtime = realtime,
            recording = { frames -> sink = frames; object : CaptureRecording {
                override fun awaitReady() = true
                override fun release(): ByteArray? = null
            } },
            active = { true },
            credential = { SECRET },
            partial = { _, _, _ -> },
            final = { _, _, _, _, text, _ -> finals += text },
            error = { _, _, message -> errors += message })
    }

    private fun press(harness: Harness, span: DiagnosticSpan, frames: Int = 3, audio: ByteArray? = null) {
        harness.voice.open("owner", CaptureOwner.Page, CAPTURE, CapturePurpose.Dictation)
        repeat(frames) { harness.sink!!.invoke(frame()) }
        harness.voice.finish(CAPTURE, SUBMISSION, span.traceId, CapturePurpose.Dictation, span, audio)
    }

    private fun withTrace(work: (DiagnosticLog, DiagnosticSpan) -> Unit) {
        val folder: File = Files.createTempDirectory("doubao-capture-").toFile()
        try {
            DiagnosticLog(folder, build = "fixture").use { log ->
                work(log, log.span(component = "capture.submission", businessRefs = JSONObject().put("submissionId", SUBMISSION)))
            }
        } finally { folder.deleteRecursively() }
    }

    private fun rows(log: DiagnosticLog, span: DiagnosticSpan): List<Pair<JSONObject, JSONObject>> =
        log.readTrace(span.traceId).let { events -> (0 until events.length()).map { i ->
            val row = events.getJSONObject(i)
            row to JSONObject(log.readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        } }

    private fun transcription(log: DiagnosticLog, span: DiagnosticSpan): JSONObject {
        val (row, data) = rows(log, span).single { it.first.getString("eventType") == "capture.transcription" }
        assertEquals("the event meets the diagnostic contract: $row", 0, row.optJSONArray("contractIssues")?.length() ?: 0)
        assertFalse("no credential in diagnostics", data.toString().contains(SECRET))
        return data
    }

    private fun failures(log: DiagnosticLog, span: DiagnosticSpan): List<JSONObject> =
        rows(log, span).filter { it.first.getString("eventType") == "capture.transcription.failed" }.map { (row, data) ->
            assertEquals("the event meets the diagnostic contract: $row", 0, row.optJSONArray("contractIssues")?.length() ?: 0)
            data
        }

    private fun event(type: String) = JSONObject().put("type", type)
    private fun completed(text: String) = event("conversation.item.input_audio_transcription.completed")
        .put("item_id", "item_1").put("transcript", text)
    private fun frame() = ByteArray(640) { (it * 7 % 251).toByte() }

    private companion object {
        const val SECRET = "doubao-fixture-key-never-real"
        const val PATH = "/api/v3/speech-to-text/realtime"
        const val CAPTURE = "capture-1"
        const val SUBMISSION = "submission-1"
    }
}
