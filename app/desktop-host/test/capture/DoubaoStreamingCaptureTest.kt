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

    private fun press(harness: Harness, span: DiagnosticSpan, frames: Int = 3) {
        harness.voice.open("owner", CaptureOwner.Page, CAPTURE, CapturePurpose.Dictation)
        repeat(frames) { harness.sink!!.invoke(frame()) }
        harness.voice.finish(CAPTURE, SUBMISSION, span.traceId, CapturePurpose.Dictation, span)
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
