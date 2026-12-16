package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.logging.diagnostics.DiagnosticContract
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.recordCardEditDiagnostic
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CardEditDiagnosticTest {
    private fun data() = JSONObject().put("composing", false).put("rerendered", false)
        .put("baseRevision", "1".repeat(64)).put("resultRevision", "2".repeat(64))
        .put("lengthBefore", 40).put("lengthAfter", 12).put("explicitDelete", false)

    @Test fun saveDiagnosticsAcceptOnlyDeclaredFactsWithoutCardText() {
        val root = Files.createTempDirectory("card-edit-diagnostic").toFile()
        try {
            DiagnosticLog.configure(File(root, "diagnostics"))
            val valid = JSONObject().put("event", "card.save.shrunk").put("data", data()).toString()
            assertTrue(recordCardEditDiagnostic(valid))
            val plain = JSONObject().put("event", "card.save").put("data", data()).toString()
            assertTrue(recordCardEditDiagnostic(plain))
            val withBody = JSONObject(data().toString()).put("content", "秘密正文")
            assertFalse(recordCardEditDiagnostic(JSONObject().put("event", "card.save").put("data", withBody).toString()))
            assertFalse(recordCardEditDiagnostic(JSONObject().put("event", "card.save.other").put("data", data()).toString()))
            val diverged = JSONObject().put("screenLength", 40).put("savedLength", 12)
                .put("blockCount", 2).put("firstDifferentBlock", 1)
            assertTrue(recordCardEditDiagnostic(JSONObject().put("event", "card.save.diverged").put("data", diverged).toString()))
            assertTrue(recordCardEditDiagnostic(JSONObject().put("event", "card.open.diverged").put("data", diverged).toString()))
            assertFalse(recordCardEditDiagnostic(JSONObject().put("event", "card.save.diverged")
                .put("data", JSONObject(diverged.toString()).put("content", "秘密正文")).toString()))
            assertFalse(recordCardEditDiagnostic("{bad"))
            val stored = File(root, "diagnostics").walkTopDown().filter(File::isFile)
                .mapNotNull { runCatching { it.readBytes().toString(Charsets.UTF_8) }.getOrNull() }
            assertTrue(stored.none { it.contains("秘密正文") })
            assertEquals(0, DiagnosticContract.validateEvent("card.save", data(), JSONObject(), "").length())
            assertEquals(0, DiagnosticContract.validateEvent("card.save.shrunk", data(), JSONObject(), "").length())
            assertEquals(0, DiagnosticContract.validateEvent("card.save.diverged", diverged, JSONObject(), "").length())
            assertEquals(0, DiagnosticContract.validateEvent("card.open.diverged", diverged, JSONObject(), "").length())
        } finally {
            runCatching { DiagnosticLog.current?.close() }
            root.deleteRecursively()
        }
    }
}
