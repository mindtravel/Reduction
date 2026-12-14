package com.mindtravel.reduction.checks.deliverybenchmarks

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DiagnosticDigestTest {
    @Test
    fun keepsTheKindAndMessageOfAnInvalidModelOutput() {
        val directory = Files.createTempDirectory("digest-invalid-").toFile()
        val log = DiagnosticLog(directory)
        try {
            val trace = "digest-invalid-trace"
            log.context(trace, "workspace", JSONObject().put("sessionId", "subagent-1"))
                .event("workspace.invalid_model_output",
                    JSONObject().put("kind", "INVALID_OUTPUT")
                        .put("message", "模型调用了未声明的工具：read_missing").put("round", 2),
                    eventId = "invalid-1")
            val digest = DiagnosticDigestReader.read(log)
            assertEquals(1, digest.invalidModelOutputs)
            val event = digest.interesting.single { it.optString("eventType") == "workspace.invalid_model_output" }
            assertEquals("INVALID_OUTPUT", event.optString("kind"))
            assertEquals("模型调用了未声明的工具：read_missing", event.optString("message"))
            assertTrue(digest.lastInvalidReason.contains("INVALID_OUTPUT"))
            assertTrue(digest.lastInvalidReason.contains("read_missing"))
        } finally {
            log.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun truncatesALongMessageAndNamesTheLatestReason() {
        val directory = Files.createTempDirectory("digest-long-").toFile()
        val log = DiagnosticLog(directory)
        try {
            val trace = "digest-long-trace"
            val context = log.context(trace, "workspace", JSONObject().put("sessionId", "worker-1"))
            val long = "参".repeat(400)
            context.event("workspace.invalid_model_output",
                JSONObject().put("kind", "INVALID_OUTPUT").put("message", long).put("round", 1), eventId = "old")
            context.event("workspace.invalid_model_output",
                JSONObject().put("kind", "MISSING_REQUIRED_TOOL").put("message", "later reason").put("round", 2),
                eventId = "new")
            val digest = DiagnosticDigestReader.read(log)
            val events = digest.interesting.filter { it.optString("eventType") == "workspace.invalid_model_output" }
            assertEquals(2, events.size)
            assertTrue(events.all { it.optString("message").length <= 300 })
            assertEquals("MISSING_REQUIRED_TOOL: later reason", digest.lastInvalidReason)
        } finally {
            log.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun anEmptyCompletionWithoutAReasonDoesNotBecomeABlankField() {
        val directory = Files.createTempDirectory("digest-empty-").toFile()
        val log = DiagnosticLog(directory)
        try {
            val trace = "digest-empty-trace"
            log.context(trace, "workspace", JSONObject().put("sessionId", "orchestrator-1"))
                .event("workspace.model.completed_without_output", JSONObject().put("round", 3), eventId = "empty-1")
            val digest = DiagnosticDigestReader.read(log)
            assertEquals(1, digest.emptyCompletions)
            val event = digest.interesting.single { it.optString("eventType") == "workspace.model.completed_without_output" }
            assertFalse(event.has("kind") && event.optString("kind").isBlank())
            assertFalse(event.has("message") && event.optString("message").isBlank())
            assertEquals("completed_without_output", digest.lastInvalidReason)
        } finally {
            log.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun anEventWithoutADataReferenceIsIgnoredRatherThanCrashing() {
        val directory = Files.createTempDirectory("digest-noref-").toFile()
        val log = DiagnosticLog(directory)
        try {
            assertNull(DiagnosticDigestReader.eventData(log, JSONObject().put("eventType", "workspace.invalid_model_output")))
        } finally {
            log.close()
            directory.deleteRecursively()
        }
    }
}
