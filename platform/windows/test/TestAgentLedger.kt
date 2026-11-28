package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.journal.RunLedgerDatabase
import com.mindtravel.reduction.feature.chat.model.tools.AgentRuns
import java.io.File
import java.nio.file.Files

internal fun testAgentRuns(file: File = Files.createTempDirectory("desktop-ledger-test-").resolve("harness.sqlite3").toFile()): AgentRuns =
    AgentRuns(RunLedgerDatabase(JdbcLedger(file)), File(file.parentFile, file.name + ".events"))
