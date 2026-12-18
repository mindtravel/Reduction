package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DiagnosticLogTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun log(folder: File = temporary.newFolder()) = DiagnosticLog(folder, "fixture-build", freeSpace = { Long.MAX_VALUE })
    private fun payload(log: DiagnosticLog, event: JSONObject) = JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8))

    @Test fun retainsLargeOldEvidenceAcrossRestartAndDeduplicatesIt() {
        val root = temporary.newFolder()
        val log = log(root)
        val context = log.context("conversation-1", "assistant", JSONObject().put("originMessageId", "message-1"))
        val large = "报销原文\n".repeat(100_000) + "TAIL_SENTINEL"
        val first = context.text(large)
        val repeated = context.text(large)
        assertEquals(first.getString("sha256"), repeated.getString("sha256"))
        val event = context.event("trace.finished", JSONObject().put("result", "ok").put("output", first))!!
        assertEquals("fixture-build", event.getString("build"))
        assertTrue(root.walkTopDown().filter(File::isFile).all { it.setLastModified(1L) })
        val reopened = log(root)
        assertEquals(large, reopened.readEvidence(first).toString(Charsets.UTF_8))
        val saved = reopened.readTrace("conversation-1").getJSONObject(0)
        assertEquals("message-1", saved.getJSONObject("businessRefs").getString("originMessageId"))
        assertTrue(first.similar(payload(reopened, saved).getJSONObject("output")))
        assertEquals(listOf("conversation-1"), reopened.traceIds())
        assertEquals("retain_all", reopened.status().getString("retention"))
        assertFalse(reopened.status().getBoolean("automaticDeletion"))
        assertTrue(reopened.status().getBoolean("complete"))
    }

    @Test fun cachedRedactionNeverRetainsTextAfterNewSecretRegistration() {
        val redactor = DiagnosticRedactor()
        assertEquals("prefix secret-late-42", redactor.text("prefix secret-late-42"))
        redactor.register("secret-late-42")
        assertEquals("prefix [redacted]", redactor.text("prefix secret-late-42"))
    }

    @Test fun credentialsAreRemovedBeforeStorageButUsageAndBusinessPayloadSurvive() {
        val log = log()
        val context = log.context("redaction", "model")
        context.registerSecrets("unusual-live-credential-42")
        val input = JSONObject().put("apiKey", "api-secret-42")
            .put("authorization", "Basic c2VjcmV0")
            .put("max_tokens", 4096).put("prompt_tokens", 123).put("tokenId", "business-token-id")
            .put("nested", JSONObject().put("accessToken", "nested-secret-42").put("invoice", "invoice-123"))
            .put("arguments", "{\"password\":\"embedded-secret-42\",\"path\":\"/work/invoice.txt\"}")
            .put("stdout", "PATH=/work\nexport API_KEY=command-secret-42\nBearer bearer-secret-42\n卡片已保存\nunusual-live-credential-42")
        val row = context.event("trace.finished", input.put("result", "ok"))!!
        val data = payload(log, row)
        assertEquals(4096, data.getInt("max_tokens"))
        assertEquals(123, data.getInt("prompt_tokens"))
        assertEquals("business-token-id", data.getString("tokenId"))
        assertEquals("invoice-123", data.getJSONObject("nested").getString("invoice"))
        assertTrue(data.getString("arguments").contains("/work/invoice.txt"))
        assertTrue(data.getString("stdout").contains("卡片已保存"))
        val disk = log.directory.walkTopDown().filter(File::isFile).joinToString("\n") { it.readText() }
        for (secret in listOf("api-secret-42", "c2VjcmV0", "nested-secret-42", "embedded-secret-42", "command-secret-42", "bearer-secret-42", "unusual-live-credential-42"))
            assertFalse("Credential leaked: $secret", disk.contains(secret))
    }

    @Test fun rawWireJsonKeepsToolSchemaAndRedactsEncodedCredentialArguments() {
        val log = log()
        val context = log.context("wire", "transport")
        val schema = JSONObject().put("type", "object").put("properties", JSONObject()
            .put("apiKey", JSONObject().put("type", "string").put("description", "Optional authentication input").put("default", "schema-default-secret"))
            .put("count", JSONObject().put("type", "integer")))
        val raw = JSONObject().put("tools", JSONArray().put(JSONObject().put("parameters", schema)))
            .put("arguments", JSONObject().put("apiKey", "encoded-wire-secret").put("subject", "complete invoice").toString()).toString()
        val ref = context.text(raw, "application/json")
        val stored = JSONObject(log.readEvidence(ref).toString(Charsets.UTF_8))
        val fields = stored.getJSONArray("tools").getJSONObject(0).getJSONObject("parameters").getJSONObject("properties")
        assertEquals("string", fields.getJSONObject("apiKey").getString("type"))
        assertEquals("Optional authentication input", fields.getJSONObject("apiKey").getString("description"))
        assertEquals("integer", fields.getJSONObject("count").getString("type"))
        assertEquals("complete invoice", JSONObject(stored.getString("arguments")).getString("subject"))
        assertFalse(stored.toString().contains("encoded-wire-secret"))
        assertFalse(stored.toString().contains("schema-default-secret"))
    }

    @Test fun explicitContextsDoNotMixConcurrentTracesOrNestedCalls() {
        val log = log()
        val first = log.context("first", "assistant", JSONObject().put("originMessageId", "one"))
        val second = log.context("second", "assistant", JSONObject().put("originMessageId", "two"))
        val shell = first.child("shell", JSONObject().put("callId", "shell-1"))
        val card = shell.child("card", JSONObject().put("callId", "card-1"))
        val executor = Executors.newFixedThreadPool(4)
        try {
            val jobs = (0 until 40).map { index -> Callable {
                val selected = if (index % 2 == 0) card else second
                selected.event("tool.returned", JSONObject().put("index", index)) ?: error("Lost event")
            } }
            executor.invokeAll(jobs).forEach { it.get(5, TimeUnit.SECONDS) }
        } finally { executor.shutdownNow() }
        val sequences = mutableSetOf<Long>()
        for ((id, origin) in listOf("first" to "one", "second" to "two")) {
            val events = log.readTrace(id)
            assertEquals(20, events.length())
            for (i in 0 until events.length()) {
                val event = events.getJSONObject(i)
                assertEquals(origin, event.getJSONObject("businessRefs").getString("originMessageId"))
                assertTrue(sequences.add(event.getLong("sequence")))
                if (id == "first") {
                    assertEquals(shell.spanId, event.getString("parentSpanId"))
                    assertEquals("card-1", event.getJSONObject("businessRefs").getString("callId"))
                }
            }
        }
    }

    @Test fun binaryAttachmentsRemainByteExactAndCorruptionIsRefused() {
        val log = log()
        val context = log.context("image", "attachment")
        val bytes = ByteArray(800_000) { (it % 251).toByte() }
        val ref = context.blob(bytes, "image/png", "photo.png")
        assertArrayEquals(bytes, log.readEvidence(ref))
        val hash = ref.getString("sha256")
        assertEquals(hash, log.evidenceLocation(ref).name)
        log.evidenceLocation(ref).appendText("damage")
        assertTrue(runCatching { log.readEvidence(ref) }.isFailure)
        val failed = context.blob(bytes, "image/png", "photo.png")
        assertFalse(failed.getBoolean("complete"))
        assertFalse(log.status().getBoolean("complete"))
    }

    @Test fun lowSpaceWarnsWithoutEvictingOrTruncating() {
        val root = temporary.newFolder()
        val warnings = mutableListOf<JSONObject>()
        val log = DiagnosticLog(root, freeSpace = { 12L }, warning = { warnings += it }, lowSpaceBytes = 1024)
        val context = log.context("low-space", "tool")
        val body = "FULL-CONTENT".repeat(10_000)
        val ref = context.text(body)
        assertEquals(body, log.readEvidence(ref).toString(Charsets.UTF_8))
        assertNotNull(context.event("trace.finished", JSONObject().put("result","ok").put("body", ref)))
        val status = log.status()
        assertEquals(12L, status.getLong("availableBytes"))
        assertTrue(status.getBoolean("migrationRequired"))
        assertTrue(status.getBoolean("complete"))
        assertEquals("low_space", warnings.single().getString("code"))
        assertFalse(log(root).status().getBoolean("migrationRequired"))
    }

    @Test fun writeFailureIsExplicitAndSurvivesRestart() {
        val root = temporary.newFolder()
        val log = log(root)
        File(log.storageDirectory, "traces/failed-write").mkdirs()
        File(log.storageDirectory, "traces/failed-write/evidence").writeText("blocks the evidence directory")
        val context = log.context("failed-write", "tool")
        val evidence = context.text("must not vanish silently")
        assertFalse(evidence.getBoolean("complete"))
        assertEquals("write_failed", evidence.getString("completeness"))
        assertNull(context.event("tool.returned", JSONObject().put("result", evidence)))
        assertFalse(log.status().getBoolean("complete"))
        assertEquals("failed-write", log.status().getJSONArray("incompleteTraces").getString(0))
        val restarted = log(root)
        assertFalse(restarted.status().getBoolean("complete"))
        assertTrue(restarted.status().getJSONArray("warnings").length() > 0)
        assertEquals(0, restarted.readTrace("failed-write").length())
    }

    @Test fun unknownVersionsAndPathTraversalAreRejectedWithoutMutatingEvidence() {
        val root = temporary.newFolder()
        val log = log(root)
        assertTrue(runCatching { log.context("../escape", "tool") }.isFailure)
        val ref = log.context("versioned", "tool").text("kept")
        val altered = JSONObject(ref.toString()).put("schemaVersion", 999)
        assertTrue(runCatching { log.readEvidence(altered) }.isFailure)
        val manifest = File(log.storageDirectory, "manifest.json")
        val foreign = JSONObject(manifest.readText()).put("schemaVersion", 999).toString()
        manifest.writeText(foreign)
        assertFalse(log(root).status().getBoolean("initialized"))
        assertEquals(foreign, manifest.readText())
        assertEquals("kept", log.readEvidence(ref).toString(Charsets.UTF_8))
    }

    @Test fun failuresKeepCauseChainAndAllStackEntries() {
        val log = log()
        val context = log.context("exception", "shell")
        context.registerSecrets("secret-output-42")
        val inner = IOException("disk secret-output-42")
        val outer = IllegalStateException("write failed", inner)
        val event = context.failure("tool.failed", outer, JSONObject().put("exitCode", 7))!!
        val data = payload(log, event)
        assertEquals(7, data.getInt("exitCode"))
        val causes = data.getJSONArray("exception")
        assertEquals(2, causes.length())
        assertEquals(outer.stackTrace.size, causes.getJSONObject(0).getJSONArray("stack").length())
        assertEquals(inner.stackTrace.size, causes.getJSONObject(1).getJSONArray("stack").length())
        assertEquals("disk [redacted]", causes.getJSONObject(1).getString("message"))
    }

    @Test fun interruptedCaptureRetainsReceivedBytesWithoutClaimingCompleteOutput() {
        val log = log()
        val context = log.context("interrupted-output", "shell")
        val capture = context.openTextCapture("combined-output")
        capture.append("already received\npartial tail")
        capture.interrupted("pipe closed unexpectedly")
        val reference = capture.finish()
        assertFalse(reference.getBoolean("complete"))
        assertEquals("source_interrupted", reference.getString("completeness"))
        assertTrue(runCatching { log.readEvidence(reference) }.isFailure)
        val segments = reference.getJSONArray("segments")
        val retained = (0 until segments.length()).joinToString("") {
            log.readEvidence(segments.getJSONObject(it)).toString(Charsets.UTF_8)
        }
        assertEquals("already received\npartial tail",retained)
        assertTrue((0 until log.readTrace("interrupted-output").length()).any {
            log.readTrace("interrupted-output").getJSONObject(it).getString("eventType") == "evidence.capture.interrupted"
        })
    }

    @Test fun streamedTextKeepsAllOutputAndRedactsSecretsSplitAcrossChunks() {
        val log = log()
        val context = log.context("stream", "shell")
        context.registerSecrets("registered-secret-71")
        val capture = context.openTextCapture("stderr")
        capture.append("before\nAuthorization: Bear")
        capture.append("er cross-chunk-secret-71\nAPI_")
        capture.append("KEY=assignment-secret-71\nregistered-sec")
        capture.append("ret-71\n-----BEGIN PRIVATE KEY-----\nprivate-")
        capture.append("key-body-secret-71\n-----END PRIVATE KEY-----\n")
        val business = (1..20_000).joinToString("\n", postfix = "\n") { "line-$it: verified invoice" }
        for (chunk in business.chunked(137)) capture.append(chunk)
        capture.append("last-line-without-newline")
        val ref = capture.finish()
        val output = log.readEvidence(ref).toString(Charsets.UTF_8)
        assertTrue(ref.getBoolean("complete"))
        assertTrue(ref.getJSONArray("segments").length() > 1)
        assertTrue(output.contains(business))
        assertTrue(output.endsWith("last-line-without-newline"))
        assertEquals(ref.toString(), capture.finish().toString())
        assertTrue(runCatching { capture.append("late") }.isFailure)
        val disk = log.directory.walkTopDown().filter(File::isFile).joinToString("\n") { it.readText() }
        for (secret in listOf("cross-chunk-secret-71", "assignment-secret-71", "registered-secret-71", "private-key-body-secret-71"))
            assertFalse("Stream credential leaked: $secret", disk.contains(secret))
        val events = log.readTrace("stream")
        assertEquals("evidence.capture.finished", events.getJSONObject(events.length() - 1).getString("eventType"))
        val reopened = log(log.directory)
        assertEquals(output, reopened.readEvidence(ref).toString(Charsets.UTF_8))
    }
}
