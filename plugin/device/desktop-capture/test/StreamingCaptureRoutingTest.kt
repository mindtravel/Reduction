package com.mindtravel.reduction.plugin.device.desktopcapture

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * The one voice-service switch decides whether the whole listen/IME chain goes to the realtime
 * capture or to the ordinary whole-recording ASR path. Both owners (conversation and dictation)
 * share the same routing, and switching back never connects the realtime provider again.
 */
class StreamingCaptureRoutingTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(10)

    private class FakeStreaming(val wav: ByteArray) : StreamingCapture {
        val calls = mutableListOf<String>()
        val finishes = mutableListOf<Triple<String, String, String?>>()
        val purposes = mutableListOf<CapturePurpose>()
        var on = true
        override fun enabled() = on
        override fun open(ownerId: String, owner: CaptureOwner, captureId: String, purpose: CapturePurpose): CaptureRecording {
            calls += "open:${owner.name}:${purpose.name}"
            return object : CaptureRecording {
                override fun awaitReady() = true
                override fun release() = wav
            }
        }
        override fun finish(captureId: String, submissionId: String, traceId: String?, purpose: CapturePurpose) {
            calls += "finish"
            finishes += Triple(captureId, submissionId, traceId)
            purposes += purpose
        }
        override fun cancel(captureId: String) { calls += "cancel" }
        override fun releaseOwner(owner: String) { calls += "releaseOwner" }
    }

    private fun wav(): ByteArray = ByteArrayOutputStream().also { bytes ->
        fun word(value: Int) { bytes.write(value); bytes.write(value ushr 8) }
        fun integer(value: Int) { word(value); word(value ushr 16) }
        bytes.write("RIFF".toByteArray()); integer(3236); bytes.write("WAVEfmt ".toByteArray())
        integer(16); word(1); word(1); integer(16000); integer(32000); word(2); word(16)
        bytes.write("data".toByteArray()); integer(3200); bytes.write(ByteArray(3200))
    }.toByteArray()

    @Test
    fun theSwitchSendsConversationAndDictationToTheSameChainAndBack() {
        val streaming = FakeStreaming(wav())
        val submissions = mutableListOf<CaptureSubmission>()
        var ordinaryOpened = 0
        val worker = java.util.concurrent.Executor { it.run() }
        CaptureCoordinator(
            openHost = {
                ordinaryOpened++
                object : CaptureRecording {
                    override fun awaitReady() = true
                    override fun release() = wav()
                }
            },
            submit = { submissions += it },
            worker = worker,
            diagnostics = { null },
            streaming = streaming
        ).use { coordinator ->
            fun id() = UUID.randomUUID().toString()
            val owner = coordinator.register(JSONObject().put("protocol",2).put("ownerId",id()).put("kind","Pet"))
            fun request() = JSONObject().put("ownerId",owner.getString("ownerId"))
                .put("token",owner.getString("token")).put("epoch",owner.getString("epoch"))
            var sequence = 0
            fun command(action: String, captureId: String) = request().put("action",action)
                .put("captureId",captureId).put("sequence",++sequence).put("commandId",id())

            // Chat and dictation both take the realtime chain; the ordinary microphone is untouched.
            for (purpose in listOf("Chat","Dictation")) {
                val capture = id()
                val begin = coordinator.command(command("Begin",capture).put("source","HostMicrophone").put("purpose",purpose))
                // The Windows pet reads this snapshot flag to hide "识别中…" and the tidy wording.
                assertTrue(begin.getJSONObject("capture").getBoolean("streaming"))
                coordinator.command(command("PrepareSend",capture))
                coordinator.command(command("CommitSend",capture))
            }
            assertEquals(listOf("open:Pet:Chat", "finish", "open:Pet:Dictation", "finish"), streaming.calls)
            assertEquals(0, ordinaryOpened)
            assertTrue(submissions.isEmpty())

            // Switching the same switch back puts both back on the ordinary whole-recording route.
            streaming.on = false
            for (purpose in listOf("Chat","Dictation")) {
                val capture = id()
                val begin = coordinator.command(command("Begin",capture).put("source","HostMicrophone").put("purpose",purpose))
                assertFalse(begin.getJSONObject("capture").getBoolean("streaming"))
                coordinator.command(command("PrepareSend",capture))
                coordinator.command(command("CommitSend",capture))
            }
            assertEquals(2, ordinaryOpened)
            assertEquals(2, submissions.size)
            assertEquals(setOf(CapturePurpose.Chat, CapturePurpose.Dictation), submissions.map { it.purpose }.toSet())
        }
    }

    @Test
    fun submissionKeepsTheOriginalIdAndHostKnownCaptureTrace() {
        val root = java.nio.file.Files.createTempDirectory("capture-link").toFile()
        val log = com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(root, "fixture")
        val streaming = FakeStreaming(wav())
        val worker = java.util.concurrent.Executor { it.run() }
        try {
            CaptureCoordinator(
                openHost = {
                    object : CaptureRecording {
                        override fun awaitReady() = true
                        override fun release() = wav()
                    }
                }, submit = {}, worker = worker, diagnostics = { log }, streaming = streaming
            ).use { coordinator ->
                fun id() = UUID.randomUUID().toString()
                val owner = coordinator.register(JSONObject().put("protocol",2).put("ownerId",id()).put("kind","Pet"))
                var sequence = 0
                fun command(action: String, captureId: String) = JSONObject()
                    .put("ownerId",owner.getString("ownerId")).put("token",owner.getString("token"))
                    .put("epoch",owner.getString("epoch")).put("action",action)
                    .put("captureId",captureId).put("sequence",++sequence).put("commandId",id())
                val captureId = id()
                coordinator.command(command("Begin",captureId).put("source","HostMicrophone").put("purpose","Chat"))
                coordinator.command(command("PrepareSend",captureId))
                val committed = coordinator.command(command("CommitSend",captureId)).getJSONObject("capture")
                val submission = committed.getString("submissionId")
                val expectedTrace = "capture-${coordinator.epoch}-$captureId"
                val finished = streaming.finishes.single()
                assertEquals(captureId, finished.first)
                assertEquals(submission, finished.second)
                assertEquals(expectedTrace, finished.third)
                assertEquals(expectedTrace, coordinator.submissionTrace(submission))
                val events = log.readTrace(expectedTrace)
                val bound = (0 until events.length()).map(events::getJSONObject)
                    .single { it.getString("eventType") == "capture.bound" }
                val data = JSONObject(log.readEvidence(bound.getJSONObject("dataRef")).toString(Charsets.UTF_8))
                assertEquals(captureId, data.getString("captureId"))
                assertEquals(submission, data.getString("submissionId"))
            }
        } finally {
            log.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun petHoldReportsStartAndEndForTheCardHighlight() {
        val events = mutableListOf<String>()
        val worker = java.util.concurrent.Executor { it.run() }
        CaptureCoordinator(
            openHost = {
                object : CaptureRecording {
                    override fun awaitReady() = true
                    override fun release() = wav()
                }
            },
            submit = {},
            worker = worker,
            diagnostics = { null },
            onRecordingChanged = { owner, active -> events += "${owner.name}:$active" }
        ).use { coordinator ->
            fun id() = UUID.randomUUID().toString()
            val owner = coordinator.register(JSONObject().put("protocol",2).put("ownerId",id()).put("kind","Pet"))
            var sequence = 0
            fun command(action: String, captureId: String) = JSONObject()
                .put("ownerId",owner.getString("ownerId")).put("token",owner.getString("token"))
                .put("epoch",owner.getString("epoch")).put("action",action)
                .put("captureId",captureId).put("sequence",++sequence).put("commandId",id())
            val first = id()
            coordinator.command(command("Begin",first).put("source","HostMicrophone").put("purpose","Chat"))
            assertEquals(listOf("Pet:true"), events)
            coordinator.command(command("PrepareSend",first))
            assertEquals(listOf("Pet:true","Pet:false"), events)
            coordinator.command(command("CommitSend",first))
            val second = id()
            coordinator.command(command("Begin",second).put("source","HostMicrophone").put("purpose","Chat"))
            coordinator.command(command("Discard",second))
            assertEquals(listOf("Pet:true","Pet:false","Pet:true","Pet:false"), events)
        }
    }
}
