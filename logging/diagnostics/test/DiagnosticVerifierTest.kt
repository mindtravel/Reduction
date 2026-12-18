package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class DiagnosticVerifierTest {
    @get:Rule val temporary = TemporaryFolder()
    private data class Fixture(val log: DiagnosticLog, val root: DiagnosticContext, val history: File)
    private fun fixture(profile: String = "text_chat", withInput: Boolean = true, uiSubscribed: Boolean = false, links: JSONArray = JSONArray(), modelExpected: Boolean = false): Fixture {
        val folder = temporary.newFolder()
        val log = DiagnosticLog(File(folder, "diagnostics"), "fixture-build", freeSpace = { Long.MAX_VALUE })
        val root = log.context("message-1", "conversation", JSONObject().put("conversationId", "conversation-1").put("originMessageId", "message-1").put("notificationSource", "desktop").put("inputAttemptId", "input-attempt-1"), links = links)
        root.event("trace.started", JSONObject().put("profile", profile).put("profileVersion", 2)
            .put("conditions", JSONObject().put("uiSubscribed", uiSubscribed).put("remoteExpected", false).put("modelExpected", modelExpected)))
        val history = File(folder, "business-history.json")
        history.writeText(JSONObject().put("message-1", "hello").put("reply-1", "saved reply").toString())
        if (withInput) {
            root.event("conversation.input.submitted", JSONObject().put("raw", "hello").put("shown", "hello").put("attachments", JSONArray()))
            root.event("conversation.input.persisted", JSONObject().put("text", "hello").put("messageId", "message-1").put("attachments", JSONArray()))
        }
        return Fixture(log, root, history)
    }
    private fun readback(fixture: Fixture): (JSONObject) -> JSONObject = { request ->
        val data = request.getJSONObject("data")
        val id = data.optString("messageId")
        val persisted = JSONObject(fixture.history.readText())
        val expected = if (request.getString("eventType") == "conversation.input.persisted") data.optString("text") else data.optString("content")
        JSONObject().put("verified", persisted.has(id) && persisted.optString(id) == expected)
            .put("evidence", JSONObject().put("messageId", id).put("observedContent", persisted.optString(id)))
    }
    private fun model(root: DiagnosticContext, failed: Boolean = false): DiagnosticContext {
        val context = root.child("model", JSONObject().put("requestId", "request-1").put("model", "fixture")
            .put("provider", "fixture").put("attempt", 1).put("providerVersion", "unknown").put("adapterVersion", "fixture-v1"))
        context.event("execution.model.planned", JSONObject().put("requestId", "request-1").put("provider", "fixture").put("model", "fixture").put("attempt", 1).put("boundary", "gateway.prepare"))
        context.event("model.request", JSONObject().put("boundary", "gateway.input").put("model", "fixture").put("provider", "fixture")
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hello"))).put("tools", JSONArray())
            .put("materials", JSONArray().put(JSONObject().put("source", "user").put("messageIndex", 0).put("sourceId", "message-1").put("revision", "revision-1").put("status", "observed"))))
        if (failed) context.failure("model.exception", IllegalStateException("provider rejected fixture"))
        context.event("model.response", JSONObject().put("boundary", "gateway.output").put("events", JSONArray())
            .put("content", "").put("streamComplete", !failed).put("doneObserved", !failed).put("elapsedNs", 10L), if (failed) "failed" else "ok")
        return context
    }
    private fun finish(fixture: Fixture) {
        fixture.root.event("conversation.reply.persisted", JSONObject().put("messageId", "reply-1").put("content", "saved reply").put("at", 10)
            .put("displayedContentDigest", hash("saved reply")).put("digestScope", "original_displayed_text"))
        fixture.root.event("chat.completed", JSONObject().put("detail", ""))
    }
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun codes(report: JSONObject) = report.getJSONArray("gaps").let { gaps -> (0 until gaps.length()).map { gaps.getJSONObject(it).getString("code") }.toSet() }
    private fun verify(fixture: Fixture) = DiagnosticVerifier(fixture.log).verify("message-1", readback(fixture))

    @Test fun failedModelCanHaveCompleteEvidenceAndBusinessReadbackIsIndependent() {
        val fixture = fixture()
        model(fixture.root, failed = true)
        fixture.root.event("chat.failed", JSONObject().put("detail", "provider rejected"))
        val report = verify(fixture)
        assertTrue(report.toString(2), report.getBoolean("complete"))
        assertEquals("chat.failed", report.getString("businessOutcome"))
        fixture.history.writeText(JSONObject().put("message-1", "different persisted input").toString())
        assertTrue("business_readback_unobserved" in codes(verify(fixture)))
        fixture.log.close()
    }

    @Test fun missingTerminalAndDuplicateTerminalAreRejected() {
        val fixture = fixture()
        val request = model(fixture.root)
        finish(fixture)
        assertTrue(verify(fixture).toString(2), verify(fixture).getBoolean("complete"))
        val source = fixture.log.readTraceReport("message-1")
        val retained = JSONArray()
        val rows = source.getJSONArray("events")
        for (i in 0 until rows.length()) if (rows.getJSONObject(i).getString("eventType") != "model.response") retained.put(rows.getJSONObject(i))
        source.put("events", retained)
        assertTrue("unclosed_call" in codes(DiagnosticVerifier(fixture.log).verifySnapshot(source, readback(fixture))))
        request.event("model.response", JSONObject().put("boundary", "gateway.output").put("events", JSONArray()).put("content", "")
            .put("streamComplete", true).put("doneObserved", true).put("elapsedNs", 11), "ok")
        assertTrue("duplicate_terminal" in codes(verify(fixture)))
        fixture.log.close()
    }

    @Test fun missingNestedOriginalCannotPassEvenWhenEventPayloadIsIntact() {
        val fixture = fixture("attachment_chat", withInput = false)
        val attachment = fixture.root.blob(byteArrayOf(1, 2, 3, 4), "image/png", "original.png")
        fixture.root.event("conversation.input.submitted", JSONObject().put("raw", "hello").put("shown", "hello").put("attachments", JSONArray().put(attachment)))
        fixture.root.event("conversation.input.persisted", JSONObject().put("text", "hello").put("messageId", "message-1").put("attachments", JSONArray().put(attachment)))
        finish(fixture)
        assertTrue(verify(fixture).toString(2), verify(fixture).getBoolean("complete"))
        val hash = attachment.getString("sha256")
        assertTrue(fixture.log.evidenceLocation(attachment).also { assertEquals(hash, it.name) }.delete())
        val broken = verify(fixture)
        assertFalse(broken.getBoolean("complete"))
        assertTrue(broken.toString(2), codes(broken).any { it.contains("evidence") || it == "storage_incomplete" })
        fixture.log.close()
    }

    @Test fun cancellationNeedsActualStopAndEffectObservation() {
        val fixture = fixture("system", withInput = false)
        val tool = fixture.root.child("tool", JSONObject().put("tool", "fixture").put("executionCallId", "execution-1"))
        tool.event("tool.requested", JSONObject().put("name", "fixture").put("arguments", "{}"))
        tool.event("cancellation.requested", JSONObject().put("requestId", "cancel-1").put("targetSpanId", tool.spanId))
        tool.event("tool.cancelled", JSONObject().put("reason", "owner requested stop"), "cancelled")
        tool.event("cancellation.observed", JSONObject().put("requestId", "cancel-1").put("targetSpanId", tool.spanId)
            .put("stopped", false).put("effectKnown", false).put("evidence", JSONObject().put("stopReceipt", "pending")), "effect_unknown")
        assertTrue("cancellation_unconfirmed" in codes(verify(fixture)))
        tool.event("cancellation.observed", JSONObject().put("requestId", "cancel-1").put("targetSpanId", tool.spanId)
            .put("stopped", true).put("effectKnown", true).put("evidence", JSONObject().put("exitObserved", true).put("writeStarted", false)), "cancelled")
        fixture.root.event("trace.finished", JSONObject().put("result", "cancelled"), "cancelled")
        assertTrue(verify(fixture).toString(2), verify(fixture).getBoolean("complete"))
        fixture.log.close()
    }

    @Test fun falseAckWrongOriginAndLateCoverageCannotHideGaps() {
        val fixture = fixture()
        finish(fixture)
        fixture.log.context("message-1", "notification", JSONObject().put("conversationId", "conversation-1")
            .put("originMessageId", "different-message").put("deliveryId", "delivery-1"))
            .event("notification.acknowledged", JSONObject().put("acknowledged", false))
        fixture.root.event("trace.coverage", JSONObject().put("stage", "delivery").put("status", "not_applicable").put("reason", "already completed"))
        val report = verify(fixture)
        assertTrue("false_acknowledgement" in codes(report))
        assertTrue("origin_identity_mismatch" in codes(report))
        assertTrue("coverage_override_refused" in codes(report))
        fixture.log.close()
    }

    @Test fun dispatchedToolCannotMasqueradeAsTargetAuthorization() {
        val fixture = fixture("system", withInput = false)
        val tool = fixture.root.child("tool", JSONObject().put("tool", "fixture").put("executionCallId", "execution-1").put("operationId", "operation-1"))
        tool.event("tool.requested", JSONObject().put("name", "fixture").put("arguments", "{}"))
        tool.event("tool.authorization", JSONObject().put("scope", "dispatch").put("allowed", true).put("requestedArguments", "{}").put("effectiveArguments", "{}"))
        tool.event("tool.executing", JSONObject().put("name", "fixture").put("arguments", "{}").put("declaration", JSONObject()))
        tool.event("tool.receipt.persisted", JSONObject().put("status", "SUCCEEDED").put("text", "written").put("receipts", JSONArray()).put("authorizedAtReturn", true))
        tool.event("tool.returned", JSONObject().put("status", "SUCCEEDED").put("text", "written").put("elapsedNs", 1).put("receipts", JSONArray()), "SUCCEEDED")
        assertTrue("target_authorization_unobserved" in codes(verify(fixture)))
        fixture.log.close()
    }

    @Test fun uninstrumentedVoiceAndRemoteWithoutPeerEvidenceRemainPartial() {
        val fixture = fixture("voice_chat")
        finish(fixture)
        assertTrue(verify(fixture).getJSONArray("checks").toString().contains("voice"))
        assertFalse(verify(fixture).getBoolean("complete"))
        fixture.log.close()
        val remote = fixture("phone_forward", withInput = false)
        assertTrue(verify(remote).getJSONArray("checks").toString().contains("remote"))
        assertFalse(verify(remote).getBoolean("complete"))
        remote.log.close()
    }

    @Test fun unknownEventsAreRetainedAndProduceMachineVerifiablePartialReport() {
        val good = fixture()
        model(good.root)
        finish(good)
        val complete = verify(good)
        assertTrue(complete.toString(2), complete.getBoolean("complete"))
        val bad = fixture()
        bad.root.event("fixture.unregistered", JSONObject().put("actual", "kept"))
        finish(bad)
        val partial = verify(bad)
        assertTrue("unknown_event" in codes(partial))
        assertEquals(1, (0 until bad.log.readTrace("message-1").length()).count { bad.log.readTrace("message-1").getJSONObject(it).optString("eventType") == "fixture.unregistered" })
        val reports = temporary.newFile("machine-reports.json")
        reports.writeText(JSONArray().put(complete).put(partial).toString())
        val repository = File(System.getProperty("reduction.repository"))
        val process = ProcessBuilder("node", File(repository, "dev/checks/logging/diagnostics/diagnostics.mjs").absolutePath, "--reports", reports.absolutePath)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.waitFor())
        good.log.close(); bad.log.close()
    }

    @Test fun catalogRejectsWrongTypesAndUnknownProfilesWithoutThrowing() {
        // The event registry is the production parser, not a test-only mirror.
        val invalid = DiagnosticContract.validateEvent("model.request", JSONObject().put("messages", "not an array"), JSONObject(), "success-ish")
        assertTrue(invalid.length() > 0)
        assertEquals("unknown_event", DiagnosticContract.validateEvent("not.registered", JSONObject(), JSONObject(), "").getJSONObject(0).getString("code"))
        assertTrue(DiagnosticContract.catalog().length() > 50)
        assertTrue(DiagnosticContract.validateEvent("trace.started", JSONObject().put("profile", "made-up").put("profileVersion", 2).put("conditions", JSONObject()), JSONObject(), "").length() > 0)
    }

    @Test fun renderedInputCannotStandInForThePersistedAssistantReply() {
        val fixture = fixture(uiSubscribed = true)
        finish(fixture)
        fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        fixture.root.event("conversation.rendered", JSONObject().put("messageId", "message-1").put("contentDigest", hash("hello")).put("pageInstanceId", "page-1"))
        assertFalse(verify(fixture).getBoolean("uiRendered"))
        assertFalse(verify(fixture).getBoolean("complete"))
        fixture.root.event("conversation.rendered", JSONObject().put("messageId", "reply-1").put("contentDigest", hash("saved reply")).put("pageInstanceId", "page-1"))
        assertTrue(verify(fixture).toString(2), verify(fixture).getBoolean("complete"))
        fixture.log.close()
    }

    @Test fun voiceLinkRequiresActualLocalCaptureOriginalAndMatchingSubmission() {
        val links = JSONArray().put(JSONObject().put("relation", "voice_input").put("traceId", "capture-1").put("submissionId", "submission-1"))
        val fixture = fixture("voice_chat", links = links)
        val capture = fixture.log.context("capture-1", "capture", JSONObject().put("captureId", "capture-1"))
        capture.event("trace.started", JSONObject().put("profile", "device").put("profileVersion", 2).put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false)))
        val resource = JSONObject().put("identity", "microphone-1").put("generation", "generation-1")
        capture.event("device.requested", resource)
        capture.event("device.ready", resource)
        capture.event("capture.bound", JSONObject().put("captureId", "capture-1").put("submissionId", "submission-1"))
        val audio = capture.blob(byteArrayOf(82, 73, 70, 70), "audio/wav", "fixture.wav")
        capture.event("capture.audio.persisted", JSONObject().put("captureId", "capture-1").put("evidence", audio))
        capture.event("capture.transcription", JSONObject().put("captureId", "capture-1").put("submissionId", "submission-1").put("text", "hello").put("raw", "hello").put("status", "observed"))
        capture.event("device.released", resource)
        finish(fixture)
        assertTrue(verify(fixture).toString(2), verify(fixture).getBoolean("complete"))
        val wrong = fixture.log.readTraceReport("message-1")
        wrong.getJSONArray("events").getJSONObject(0).getJSONArray("links").getJSONObject(0).put("submissionId", "different-submission")
        assertTrue("voice_capture_relationship" in codes(DiagnosticVerifier(fixture.log).verifySnapshot(wrong, readback(fixture))))
        wrong.getJSONArray("events").getJSONObject(0).getJSONArray("links").getJSONObject(0).put("traceId", "message-1")
        assertTrue("voice_link_cycle_or_identity" in codes(DiagnosticVerifier(fixture.log).verifySnapshot(wrong, readback(fixture))))
        fixture.log.close()
    }

    @Test fun conversationCannotSealBeforeItsLinkedPlaybackActuallyCompletes() {
        val fixture = fixture()
        val speech = fixture.log.context("speech-1", "speech", JSONObject().put("utteranceId", "utterance-1"), links = JSONArray().put(JSONObject()
            .put("relation", "reply_playback").put("traceId", "message-1").put("spanId", fixture.root.spanId)))
        speech.event("trace.started", JSONObject().put("profile", "speech").put("profileVersion", 2)
            .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false)))
        speech.event("speech.requested", JSONObject().put("utteranceId", "utterance-1").put("voice", "fixture").put("inputMode", "stream"))
        fixture.root.event("conversation.speech.linked", JSONObject().put("speechTraceId", "speech-1").put("utteranceId", "utterance-1"))
        finish(fixture)
        assertTrue("reply_playback_incomplete" in codes(verify(fixture)))
        val actual = JSONObject().put("observation", "empty_audio_queue").put("sourceCount", 0).put("endedCount", 0)
        speech.event("speech.worker.ended", JSONObject().put("utteranceId", "utterance-1").put("cancelled", false))
        speech.event("speech.playback.observed", JSONObject().put("utteranceId", "utterance-1").put("kind", "completed").put("observed", true).put("evidence", actual))
        speech.event("speech.finished", JSONObject().put("utteranceId", "utterance-1").put("playbackObservation", JSONObject()
            .put("status", "observed").put("kind", "completed").put("workerEnded", true).put("evidence", actual)), "ok")
        assertTrue(verify(fixture).toString(2), verify(fixture).getBoolean("complete"))
        fixture.root.event("conversation.speech.linked", JSONObject().put("speechTraceId", "unrelated-speech").put("utteranceId", "utterance-1"))
        assertTrue("speech_owner_mismatch" in codes(verify(fixture)))
        fixture.log.close()
    }

    private fun replyWithRegisteredSecret(declaredDigest: String? = null, renderedDigest: String? = null): Pair<Fixture, (JSONObject) -> JSONObject> {
        val fixture = fixture(uiSubscribed = true)
        val secret = "fixture-api-credential-9382"
        val original = "The actual saved reply contains $secret."
        fixture.history.writeText(JSONObject(fixture.history.readText()).put("reply-1", original).toString())
        fixture.log.registerSecret(secret)
        val prepared = fixture.root.prepare("conversation.reply.persisted", JSONObject().put("messageId", "reply-1").put("content", original).put("at", 10)
            .put("displayedContentDigest", declaredDigest ?: hash(original)).put("digestScope", "original_displayed_text"))
        val receiptFile = File(fixture.history.parentFile, "business-commit-receipt.json")
        receiptFile.writeText(JSONObject().put("eventId", prepared.getString("eventId")).put("messageId", "reply-1")
            .put("dataRefSha256", prepared.getJSONObject("dataRef").getString("sha256"))
            .put("displayedContentDigest", hash(JSONObject(fixture.history.readText()).getString("reply-1"))).toString())
        assertNotNull(fixture.log.publish(prepared))
        fixture.root.event("conversation.rendered", JSONObject().put("messageId", "reply-1").put("pageInstanceId", "page-1").put("contentDigest", renderedDigest ?: hash(original)))
        fixture.root.event("chat.completed", JSONObject().put("detail", ""))
        val readOwner: (JSONObject) -> JSONObject = { request ->
            if (request.getString("eventType") != "conversation.reply.persisted") readback(fixture)(request)
            else {
                val receipt = JSONObject(receiptFile.readText())
                val actualDigest = hash(JSONObject(fixture.history.readText()).getString("reply-1"))
                JSONObject().put("verified", request.getString("eventId") == receipt.getString("eventId") &&
                    request.getJSONObject("dataRef").getString("sha256") == receipt.getString("dataRefSha256") &&
                    request.getJSONObject("data").optString("displayedContentDigest") == actualDigest &&
                    receipt.getString("displayedContentDigest") == actualDigest).put("evidence", receipt)
            }
        }
        return fixture to readOwner
    }

    @Test fun originalDisplayDigestAndIndependentReceiptAllowRedactedStoredReplyToBeVerified() {
        val (fixture, readOwner) = replyWithRegisteredSecret()
        val events = fixture.log.readTrace("message-1")
        val reply = (0 until events.length()).map(events::getJSONObject).single { it.optString("eventType") == "conversation.reply.persisted" }
        val payload = JSONObject(fixture.log.readEvidence(reply.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        assertFalse(payload.getString("content").contains("fixture-api-credential-9382"))
        assertTrue(payload.getString("content").contains("[redacted]"))
        assertNotEquals(hash(payload.getString("content")), payload.getString("displayedContentDigest"))
        val report = DiagnosticVerifier(fixture.log).verify("message-1", readOwner)
        assertTrue(report.toString(2), report.getBoolean("complete"))
        assertTrue(report.getBoolean("uiRendered"))
        assertFalse(report.toString().contains("fixture-api-credential-9382"))
        fixture.log.close()
    }

    @Test fun matchingFrontendAndWrongOriginalDigestCannotOverrideIndependentBusinessReadback() {
        val wrong = hash("a different original reply")
        val (fixture, readOwner) = replyWithRegisteredSecret(wrong, wrong)
        val report = DiagnosticVerifier(fixture.log).verify("message-1", readOwner)
        assertFalse(report.getBoolean("complete"))
        assertFalse(report.getBoolean("uiRendered"))
        assertTrue("business_readback_unobserved" in codes(report))
        fixture.log.close()
    }

    @Test fun missingOriginalDigestNeverFallsBackToRedactedTextForRequiredUiCoverage() {
        for (required in listOf(false, true)) {
            val fixture = fixture(uiSubscribed = required)
            fixture.root.event("conversation.reply.persisted", JSONObject().put("messageId", "reply-1").put("content", "saved reply").put("at", 10))
            fixture.root.event("conversation.rendered", JSONObject().put("messageId", "reply-1").put("contentDigest", hash("saved reply")).put("pageInstanceId", "page-1"))
            fixture.root.event("chat.completed", JSONObject().put("detail", ""))
            val report = verify(fixture)
            assertEquals(report.toString(2), !required, report.getBoolean("complete"))
            assertFalse(report.getBoolean("uiRendered"))
            if (required) assertTrue("display_digest_missing" in codes(report))
            fixture.log.close()
        }
    }

    @Test fun aRejectedPreparseSubmissionIsCompleteWithoutClaimingAcceptedInputOrVoiceExecution() {
        val fixture = fixture("voice_chat", withInput = false, uiSubscribed = true, modelExpected = true)
        val attempt = fixture.root.child("conversation.submission", JSONObject().put("submissionAttemptId", "submission-1"))
        attempt.event("conversation.submission.started", JSONObject().put("source", "voice").put("raw", "unchanged rejected text")
            .put("attachmentRequestRef", attempt.text("[broken-json")).put("voiceSubmissionId", "invalid submission"))
        attempt.event("conversation.submission.finished", JSONObject().put("result", "rejected").put("reason", "invalid_attachments"), "denied")
        val report = verify(fixture)
        assertTrue(report.toString(2), report.getBoolean("complete"))
        assertEquals("rejected", report.getString("businessOutcome"))
        assertFalse(report.getBoolean("conversationPersisted")); assertFalse(report.getBoolean("uiRendered"))
        fixture.log.close()
    }

    @Test fun failedThenSuccessfulInputAttemptsRemainSeparateAndOldRejectionCannotHideProcessing() {
        val fixture = fixture(withInput = false)
        fun submitted(id: String) = fixture.root.child("conversation.input", JSONObject().put("inputAttemptId", id)).also {
            it.event("conversation.input.submitted", JSONObject().put("raw", "hello").put("shown", "hello").put("attachments", JSONArray()))
        }
        submitted("first-input").event("conversation.input.rejected", JSONObject().put("reason", "history_save"), "denied")
        submitted("second-input").event("conversation.input.persisted", JSONObject().put("messageId", "message-1").put("text", "hello").put("attachments", JSONArray()))
        val pending = verify(fixture)
        assertFalse(pending.getBoolean("complete"))
        assertTrue(pending.getJSONArray("checks").toString().contains("Accepted input requires"))
        finish(fixture)
        assertTrue(verify(fixture).toString(2), verify(fixture).getBoolean("complete"))
        fixture.log.close()
    }

    @Test fun aLaterRejectedSubmissionCannotExcusePreviouslyAcceptedVoiceEvidence() {
        val fixture = fixture("voice_chat")
        finish(fixture)
        val attempt = fixture.root.child("conversation.submission", JSONObject().put("submissionAttemptId", "retry-after-clear"))
        attempt.event("conversation.submission.started", JSONObject().put("source", "voice").put("raw", "retry")
            .put("attachmentRequestRef", attempt.text("[]")))
        attempt.event("conversation.submission.finished", JSONObject().put("result", "rejected").put("reason", "voice_cleared"), "denied")
        val report = verify(fixture)
        assertFalse(report.getBoolean("complete"))
        val checks = report.getJSONArray("checks")
        assertEquals("missing", (0 until checks.length()).map(checks::getJSONObject).single { it.optString("stage") == "voice" }.getString("status"))
        fixture.log.close()
    }

    @Test fun parsedAttachmentsActivateCoverageForTheGenericPicturesEntry() {
        for (count in listOf(0, 1)) {
            val fixture = fixture(withInput = false)
            val attempt = fixture.root.child("conversation.submission", JSONObject().put("submissionAttemptId", "submission-1"))
            attempt.event("conversation.submission.started", JSONObject().put("source", "pictures").put("raw", "hello").put("attachmentRequestRef", attempt.text("fixture attachment request")))
            val originals = JSONArray().apply { if (count > 0) put(attempt.blob(byteArrayOf(1, 2, 3), "image/png", "original.png")) }
            attempt.event("conversation.submission.parsed", JSONObject().put("attachmentCount", count).put("attachments", originals))
            fixture.root.event("conversation.input.submitted", JSONObject().put("raw", "hello").put("shown", "hello").put("attachments", originals))
            fixture.root.event("conversation.input.persisted", JSONObject().put("messageId", "message-1").put("text", "hello").put("attachments", JSONArray()))
            attempt.event("conversation.submission.finished", JSONObject().put("result", "accepted").put("reason", "input_accepted"), "ok")
            finish(fixture)
            val report = verify(fixture)
            assertEquals(report.toString(2), count == 0, report.getBoolean("complete"))
            fixture.log.close()
        }
    }
}
