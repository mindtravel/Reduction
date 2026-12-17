package com.mindtravel.reduction.plugin.device.desktopcapture

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * A held voice key may switch between talk and the clipboard-bound smart IME before it is released.
 * The final choice travels once with PrepareSend; older clients omit it and keep the Begin purpose.
 */
class CapturePurposeSwitchTest {

    private fun wav(): ByteArray = ByteArray(6444).apply {
        "RIFF".toByteArray().copyInto(this); "WAVEfmt ".toByteArray().copyInto(this,8); "data".toByteArray().copyInto(this,36)
        java.nio.ByteBuffer.wrap(this).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            putInt(4,6436); putInt(16,16); putShort(20,1); putShort(22,1); putInt(24,16000); putInt(28,32000)
            putShort(32,2); putShort(34,16); putInt(40,6400)
        }
    }

    private class Client(private val coordinator: CaptureCoordinator) {
        private val owner = coordinator.register(JSONObject().put("protocol",2)
            .put("ownerId",UUID.randomUUID().toString()).put("kind","Pet"))
        private var sequence = 0
        fun request(action: String, id: String? = null) = JSONObject().put("ownerId",owner.getString("ownerId"))
            .put("epoch",owner.getString("epoch")).put("token",owner.getString("token")).put("action",action)
            .put("commandId",UUID.randomUUID().toString()).put("sequence",++sequence).apply { if (id != null) put("captureId",id) }
        fun begin(purpose: String = "Chat"): String {
            val id = UUID.randomUUID().toString()
            coordinator.command(request("Begin",id).put("source","HostMicrophone").put("purpose",purpose))
            return id
        }
        fun prepare(id: String, purpose: String? = null) = coordinator.command(request("PrepareSend",id).apply {
            if (purpose != null) put("purpose",purpose)
        })
        fun commit(id: String) = coordinator.command(request("CommitSend",id))
        fun state(id: String) = coordinator.renew(owner.getString("ownerId"),
            JSONObject().put("epoch",owner.getString("epoch")).put("token",owner.getString("token")))
            .getJSONArray("captures").let { captures ->
                (0 until captures.length()).map(captures::getJSONObject).single { it.getString("id") == id }
            }
    }

    private fun coordinator(submissions: MutableList<CaptureSubmission>, streaming: StreamingCapture? = null) =
        CaptureCoordinator(
            openHost = { object : CaptureRecording {
                override fun awaitReady() = true
                override fun release() = wav()
            } },
            submit = { submissions += it },
            worker = java.util.concurrent.Executor { it.run() },
            diagnostics = { null },
            streaming = streaming
        )

    @Test fun prepareSendCarriesTheFinalVoicePurposeInBothDirections() {
        val submissions = mutableListOf<CaptureSubmission>()
        coordinator(submissions).use { coordinator ->
            val client = Client(coordinator)
            val talk = client.begin("Chat")
            val preparedTalk = client.prepare(talk, "Dictation").getJSONObject("capture")
            assertEquals("Dictation", preparedTalk.getString("purpose"))
            client.commit(talk)
            assertEquals(CapturePurpose.Dictation, submissions.single().purpose)

            val dictate = client.begin("Dictation")
            val preparedDictate = client.prepare(dictate, "Chat").getJSONObject("capture")
            assertEquals("Chat", preparedDictate.getString("purpose"))
            client.commit(dictate)
            assertEquals(CapturePurpose.Chat, submissions.last().purpose)
        }
    }

    @Test fun prepareSendWithoutPurposeKeepsTheBeginPurpose() {
        val submissions = mutableListOf<CaptureSubmission>()
        coordinator(submissions).use { coordinator ->
            val client = Client(coordinator)
            val talk = client.begin("Chat")
            client.prepare(talk)
            client.commit(talk)
            assertEquals(CapturePurpose.Chat, submissions.last().purpose)

            val dictate = client.begin("Dictation")
            client.prepare(dictate)
            client.commit(dictate)
            assertEquals(CapturePurpose.Dictation, submissions.last().purpose)
        }
    }

    @Test fun prepareSendRejectsOtherPurposesWithoutChangingTheCapture() {
        val submissions = mutableListOf<CaptureSubmission>()
        coordinator(submissions).use { coordinator ->
            val client = Client(coordinator)
            val id = client.begin("Chat")
            for (bad in listOf("Annotation","Realtime","Bogus")) {
                val error = runCatching { client.prepare(id, bad) }.exceptionOrNull()
                assertNotNull("PrepareSend must reject purpose $bad", error)
                val state = client.state(id)
                assertEquals("Recording", state.getString("state"))
                assertEquals("Chat", state.getString("purpose"))
                assertEquals("Undecided", state.getString("decision"))
            }
            client.prepare(id, "Dictation")
            client.commit(id)
            assertTrue("A rejected purpose must not submit or discard the capture", submissions.size == 1)
            assertEquals(CapturePurpose.Dictation, submissions.single().purpose)
        }
    }

    @Test fun streamingFinishReceivesTheFinalVoicePurpose() {
        val finished = mutableListOf<CapturePurpose>()
        val streaming = object : StreamingCapture {
            override fun enabled() = true
            override fun open(ownerId: String, owner: CaptureOwner, captureId: String, purpose: CapturePurpose) =
                object : CaptureRecording {
                    override fun awaitReady() = true
                    override fun release() = wav()
                }
            override fun finish(captureId: String, submissionId: String, traceId: String?, purpose: CapturePurpose) {
                finished += purpose
            }
            override fun cancel(captureId: String) = Unit
            override fun releaseOwner(owner: String) = Unit
        }
        coordinator(mutableListOf(), streaming).use { coordinator ->
            val client = Client(coordinator)
            val talk = client.begin("Chat")
            client.prepare(talk, "Dictation")
            client.commit(talk)
            val dictate = client.begin("Dictation")
            client.prepare(dictate, "Chat")
            client.commit(dictate)
            assertEquals(listOf(CapturePurpose.Dictation, CapturePurpose.Chat), finished)
        }
    }
}
