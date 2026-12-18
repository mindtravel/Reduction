package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class DiagnosticRemoteEvidenceTest {
    @get:Rule val temporary = TemporaryFolder()
    private data class Fixture(val local: DiagnosticLog, val remote: DiagnosticLog, val context: DiagnosticContext,
                               val bundle: JSONObject, val reference: JSONObject, val authorityFile: File,
                               val binding: JSONObject, val authority: (JSONObject) -> JSONObject)
    private fun fixture(): Fixture {
        val folder = temporary.newFolder()
        val local = DiagnosticLog(File(folder, "phone"), "phone-build", freeSpace = { Long.MAX_VALUE })
        val remote = DiagnosticLog(File(folder, "desktop"), "desktop-build", freeSpace = { Long.MAX_VALUE })
        val body = JSONObject().put("model", "fixture").put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hello")))
        val digest = DiagnosticRemoteEvidence.digest(DiagnosticRemoteEvidence.canonical(body).toByteArray())
        val correlation = JSONObject().put("transportRequestId", "request-1").put("requestDigest", digest)
            .put("peerHash", "a".repeat(64)).put("pairingGeneration", "a".repeat(64))
        fun refs(source: String) = JSONObject(correlation.toString()).put("authenticatedSource", source)
        fun begin(context: DiagnosticContext) = context.event("trace.started", JSONObject().put("profile", "phone_forward").put("profileVersion", 2)
            .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", true)))!!
        val phone = local.context("local-trace", "phone.transport", refs("pinned-desktop/fixture-key"))
        val phoneStart = begin(phone)
        phone.event("phone.transport.request", JSONObject().put("provider", "fixture").put("transportRequestId", "request-1")
            .put("requestDigest", digest).put("body", body).put("remoteInternalState", "not_observed"))
        phone.event("phone.transport.delta", JSONObject().put("offset", 0).put("text", "answer").put("endOffset", 6))
        phone.event("phone.transport.response", JSONObject().put("result", "answer").put("receivedCharacters", 6).put("modelCompletionValidated", false))
        val desktop = remote.context("remote-trace", "model.phone.forward", refs("phone/authorized-generation"))
        val desktopStart = begin(desktop)
        desktop.event("phone.model.request", JSONObject().put("boundary", "authenticated_phone.input").put("body", body))
        desktop.event("model.wire.request", JSONObject().put("boundary", "fixture.send").put("body", body))
        val frame = JSONObject().put("sequence", 1).put("elapsedNs", 1).put("data", JSONObject().put("type", "response.completed"))
        desktop.event("model.wire.response_batch", JSONObject().put("boundary", "fixture.receive").put("frames", JSONArray().put(frame)).put("firstSequence", 1).put("lastSequence", 1))
        desktop.event("model.wire.capture_closed", JSONObject().put("boundary", "fixture.receive").put("frameCount", 1).put("bodyReadComplete", true), "ok")
        desktop.event("phone.model.response", JSONObject().put("boundary", "phone.forward.transport.return").put("packets", JSONArray().put(frame))
            .put("partialText", "answer").put("elapsedNs", 10), "returned")
        val artifacts = JSONArray(); val seen = hashSetOf<String>()
        fun collect(value: Any?) {
            when (value) {
                is JSONObject -> {
                    if (value.has("schemaVersion") && value.has("sha256") && value.has("mimeType") && value.has("complete")) {
                        val sha = value.getString("sha256")
                        if (seen.add(sha)) {
                            val bytes = remote.readEvidence(value)
                            artifacts.put(JSONObject().put("sha256", sha).put("bytes", bytes.size).put("base64", Base64.getEncoder().encodeToString(bytes)))
                            if (value.getString("mimeType").contains("json")) collect(JSONObject(bytes.toString(Charsets.UTF_8)))
                        }
                    }
                    for (key in value.keys()) collect(value.opt(key))
                }
                is JSONArray -> for (i in 0 until value.length()) collect(value.opt(i))
            }
        }
        val remoteEvents = remote.readTrace("remote-trace"); collect(remoteEvents)
        val directed = JSONObject(correlation.toString()).put("direction", "request_receiver")
        val bundle = JSONObject().put("kind", DiagnosticRemoteEvidence.KIND).put("version", 1).put("correlation", directed)
            .put("remoteTrace", JSONObject().put("schemaVersion", 2).put("scope", "paired_model_transport").put("traceId", "remote-trace")
                .put("deviceId", desktopStart.getString("deviceId")).put("events", remoteEvents)).put("evidence", artifacts)
            .put("bindingReceipt", JSONObject().put("receiptId", "authenticated-import-1"))
        val reference = phone.json(bundle, "authenticated-peer-bundle")
        val binding = JSONObject(directed.toString()).put("localDeviceId", phoneStart.getString("deviceId"))
            .put("remoteDeviceId", desktopStart.getString("deviceId")).put("remoteTraceId", "remote-trace").put("bundleDigest", reference.getString("sha256"))
        // An independent owner fixture records the paired-device mapping and exact imported artifact digest.
        val authorityFile = File(folder, "authenticated-import-receipt.json")
        authorityFile.writeText(JSONObject().put("receiptId", "authenticated-import-1").put("binding", binding)
            .put("recordingProof", recordingProof(remote, reference)).toString())
        val authority: (JSONObject) -> JSONObject = { request ->
            val saved = JSONObject(authorityFile.readText())
            val valid = request.optString("eventType") == "diagnostic.remote.binding" &&
                request.getJSONObject("bindingReceipt").optString("receiptId") == saved.getString("receiptId") &&
                DiagnosticRemoteEvidence.canonical(request.getJSONObject("data")) == DiagnosticRemoteEvidence.canonical(saved.getJSONObject("binding"))
            JSONObject().put("verified", valid).put("binding", saved.getJSONObject("binding")).put("evidence", saved)
                .putOpt("recordingProof", saved.optJSONObject("recordingProof"))
        }
        phone.withLinks(JSONArray().put(JSONObject().put("relation", "remote_observation").put("evidence", reference)))
            .event("phone.transport.closed", JSONObject().put("resultObserved", true).put("closeAcknowledged", true).put("remoteStoppedObserved", false)
                .put("receivedCharacters", 6).put("localExecutionEnded", true), "returned")
        return Fixture(local, remote, phone, bundle, reference, authorityFile, binding, authority)
    }
    private fun rows(fixture: Fixture): List<Pair<JSONObject, JSONObject>> = fixture.local.readTrace("local-trace").let { events ->
        (0 until events.length()).map { val row = events.getJSONObject(it); row to JSONObject(fixture.local.readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8)) }
    }
    private fun verify(f: Fixture, ref: JSONObject = f.reference, authority: ((JSONObject) -> JSONObject)? = f.authority) =
        DiagnosticRemoteEvidence.verify(rows(f), ref, f.local::readEvidence, authority)
    private fun authorizeArtifact(f: Fixture, ref: JSONObject) {
        val receipt = JSONObject(f.authorityFile.readText()); receipt.getJSONObject("binding").put("bundleDigest", ref.getString("sha256"))
        receipt.put("recordingProof", recordingProof(f.remote, ref)); f.authorityFile.writeText(receipt.toString())
    }
    private fun recordingProof(remote: DiagnosticLog, reference: JSONObject): JSONObject {
        val source = remote.readTraceReport("remote-trace"); val events = source.getJSONArray("events"); val health = remote.status()
        return JSONObject().put("recordingComplete", source.getBoolean("storageComplete")).put("bundleDigest", reference.getString("sha256"))
            .put("sourceCutoff", JSONObject().put("traceId", "remote-trace").put("eventCount", events.length()).put("eventId", events.getJSONObject(events.length() - 1).getString("eventId"))
                .put("eventsDigest", DiagnosticRemoteEvidence.digest(DiagnosticRemoteEvidence.canonical(events).toByteArray())))
            .put("healthSnapshot", health).put("healthDigest", DiagnosticRemoteEvidence.digest(DiagnosticRemoteEvidence.canonical(health).toByteArray()))
    }

    @Test fun independentlyRecordedPeersRequireRealBindingReadbackAndCanCompleteTheLocalProfile() {
        val fixture = fixture()
        assertFalse(verify(fixture, authority = null).getBoolean("verified"))
        val verified = verify(fixture)
        assertTrue(verified.toString(2), verified.getBoolean("verified"))
        val joined = DiagnosticVerifier(fixture.local).verify("local-trace", fixture.authority)
        assertTrue(joined.toString(2), joined.getBoolean("complete"))
        fixture.authorityFile.writeText(JSONObject().put("receiptId", "different-owner").put("binding", fixture.binding).toString())
        assertFalse(verify(fixture).getBoolean("verified"))
        fixture.local.close(); fixture.remote.close()
    }

    @Test fun wrongRequestDigestPeerGenerationDirectionAndSelfClaimedCompletionCannotPass() {
        val fixture = fixture()
        val variants = listOf<(JSONObject) -> Unit>(
            { it.getJSONObject("correlation").put("transportRequestId", "another-request") },
            { it.getJSONObject("correlation").put("requestDigest", "b".repeat(64)) },
            { it.getJSONObject("correlation").put("peerHash", "c".repeat(64)) },
            { it.getJSONObject("correlation").put("pairingGeneration", "d".repeat(64)) },
            { it.getJSONObject("correlation").put("direction", "request_sender") },
            { it.put("complete", true) },
        )
        for (change in variants) {
            val altered = JSONObject(fixture.bundle.toString()).also(change)
            val reference = fixture.context.json(altered, "negative-peer-bundle")
            authorizeArtifact(fixture, reference)
            assertFalse(verify(fixture, reference).toString(2), verify(fixture, reference).getBoolean("verified"))
        }
        val unrelated = fixture.context.json(JSONObject().put("complete", true).put("message", "Everything succeeded"), "unrelated-json")
        assertFalse(verify(fixture, unrelated).getBoolean("verified"))
        fixture.local.close(); fixture.remote.close()
    }

    @Test fun authenticatedBytesStillNeedAllReferencedEvidenceAndBalancedProtocolEvents() {
        val fixture = fixture()
        val missingEvidence = JSONObject(fixture.bundle.toString()).put("evidence", JSONArray())
        var reference = fixture.context.json(missingEvidence, "missing-remote-evidence"); authorizeArtifact(fixture, reference)
        assertFalse(verify(fixture, reference).getBoolean("verified"))
        val missingClosure = JSONObject(fixture.bundle.toString())
        val previous = missingClosure.getJSONObject("remoteTrace").getJSONArray("events")
        missingClosure.getJSONObject("remoteTrace").put("events", JSONArray((0 until previous.length()).map(previous::getJSONObject).filter { it.optString("eventType") != "model.wire.capture_closed" }))
        reference = fixture.context.json(missingClosure, "missing-remote-closure"); authorizeArtifact(fixture, reference)
        assertFalse(verify(fixture, reference).getBoolean("verified"))
        val forgedEvent = JSONObject(fixture.bundle.toString())
        forgedEvent.getJSONObject("remoteTrace").getJSONArray("events").getJSONObject(0).put("recordDigest", "0".repeat(64))
        reference = fixture.context.json(forgedEvent, "forged-remote-event"); authorizeArtifact(fixture, reference)
        assertFalse(verify(fixture, reference).getBoolean("verified"))
        fixture.local.close(); fixture.remote.close()
    }

    @Test fun aKnownRemoteRecordingFailureCannotBeWashedOutByImportingOtherwiseCompleteEvents() {
        val fixture = fixture()
        val before = fixture.remote.readTrace("remote-trace").toString()
        val pending = fixture.remote.context("remote-trace", "fault-injection").prepare("trace.coverage",
            JSONObject().put("stage", "fixture").put("status", "observed").put("reason", "an observation whose evidence fails"), eventId = "missing-observation-1")
        val hash = pending.getJSONObject("dataRef").getString("sha256")
        assertTrue(fixture.remote.evidenceLocation(pending.getJSONObject("dataRef")).also { assertEquals(hash, it.name) }.delete())
        assertNull(fixture.remote.publish(pending))
        assertEquals(before, fixture.remote.readTrace("remote-trace").toString())
        authorizeArtifact(fixture, fixture.reference)
        val report = verify(fixture)
        assertFalse(report.toString(2), report.getBoolean("verified"))
        assertTrue(report.getJSONArray("gaps").toString().contains("remote_recording_health_unverified"))
        fixture.local.close(); fixture.remote.close()
    }
}
