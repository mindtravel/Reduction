package com.mindtravel.reduction.checks.desktopwindows.support

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.RunLedgerDatabase
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import java.io.File
import java.nio.file.Files

internal fun testAgentRuns(file: File = Files.createTempDirectory("desktop-ledger-test-").resolve("harness.sqlite3").toFile()): AgentRuns =
    AgentRuns(RunLedgerDatabase(JdbcLedger(file)), File(file.parentFile, file.name + ".events"))
