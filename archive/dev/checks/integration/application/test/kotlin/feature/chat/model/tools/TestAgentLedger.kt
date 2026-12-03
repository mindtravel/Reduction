package com.mindtravel.reduction.checks.application.feature.chat.model.tools

import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.RunLedgerDatabase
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
