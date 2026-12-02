package com.mindtravel.reduction.feature.chat.model.tools

import com.mindtravel.reduction.legacy.core.tools.AgentRuns

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.journal.RunLedgerDatabase
import java.io.File
import java.nio.file.Files
import org.json.JSONObject

internal fun testAgentRuns(
    file: File = Files.createTempDirectory("agent-ledger-test-").resolve("harness.sqlite3").toFile(),
    now: () -> Long = System::currentTimeMillis
): AgentRuns = AgentRuns(RunLedgerDatabase(JdbcLedger(file)), File(file.parentFile, file.name + ".events"), now)

internal fun seedAgentLedger(file: File, snapshot: JSONObject) {
    val database = RunLedgerDatabase(JdbcLedger(file))
    database.load()
    database.commit(snapshot, emptyList(), emptyList(), null)
}
