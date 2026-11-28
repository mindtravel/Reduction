package com.mindtravel.reduction

import android.content.Context
import com.mindtravel.reduction.app.openAndroidAgentLedger
import com.mindtravel.reduction.feature.chat.model.tools.AgentRuns
import java.io.File
import java.nio.file.Files

/** Exercise Android SQLite, cursor windows and the production application ledger factory. */
internal fun verifyAndroidLedger(context: Context) {
    val directory = Files.createTempDirectory(context.cacheDir.toPath(), "harness-sqlite").toFile()
    try {
        val json = File(directory, "agent-runs.json")
        val old = openAndroidAgentLedger(directory)
        val source = old.add("artifact", "project", "/project", "核对版本", criteria = listOf("版本证据"))
        old.end(source, AgentRuns.REVIEW)
        val first = openAndroidAgentLedger(directory)
        val sourceVersion = requireNotNull(first.find(source.number)).deliveryRevision
        val proof = first.add("evidence", "project", "/project", "提供依据", taskOf = source.number,
            evidenceItem = 1, evidenceRevision = sourceVersion)
        val largeText = "键🔬".repeat(300000)
        proof.evidenceRefs = mapOf("tool/check" to largeText)
        first.end(proof, AgentRuns.DONE)
        check(!json.exists())
        val restored = openAndroidAgentLedger(directory)
        restored.consumeEvidenceWakes()
        val actual = requireNotNull(restored.find(source.number))
        check(actual.deliveryRevision == sourceVersion + 1 && actual.outcome == AgentRuns.REVIEW)
        check(actual.evidenceRefs.getValue("tool/supplement/" + proof.number + "/check").endsWith(largeText))
        val replayed = openAndroidAgentLedger(directory)
        replayed.consumeEvidenceWakes()
        check(replayed.find(source.number)?.deliveryRevision == actual.deliveryRevision)
    } finally {
        directory.deleteRecursively()
    }
}
