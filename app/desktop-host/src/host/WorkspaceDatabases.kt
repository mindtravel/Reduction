package com.mindtravel.reduction.app.desktop

import com.mindtravel.reduction.logging.adapter.RecordedDiagnostics

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.diagnostics.DiagnosticLog
import com.mindtravel.reduction.superagent.host.SuperAgentWorkspaceHost
import org.json.JSONObject
import java.io.File

/** Opens the desktop SQLite stores used by production task hosts. */
fun WorkOrders(file: File) = com.mindtravel.reduction.legacy.node.orders.WorkOrders(JdbcLedger(file))
fun ManagementJournal(directory: File) = com.mindtravel.reduction.legacy.host.ManagementJournal(JdbcLedger(directory.resolve("management.sqlite3")))
fun ChiefTickets(directory: File, diagnostics: () -> DiagnosticLog? = { DiagnosticLog.current },
                 deliverDiagnostic: (DiagnosticLog, JSONObject) -> JSONObject? = { log, event -> log.publish(event) },
                 topics: com.mindtravel.reduction.legacy.host.TicketTopics = com.mindtravel.reduction.legacy.host.TicketTopics(),
                 artifacts: (JSONObject) -> com.mindtravel.reduction.legacy.host.WorkspaceArtifactAccess? = { null }) =
    com.mindtravel.reduction.legacy.host.ChiefTickets.open(directory, JdbcLedger(directory.resolve("tickets.sqlite3")),
        { diagnostics()?.let { RecordedDiagnostics(it, deliverDiagnostic) } }, topics, artifacts)

fun <R : SuperAgentWorkspaceHost> SuperAgentHarness(
    questionFile: File, projects: () -> List<String>, activePhone: () -> String?,
    receiveAnswer: (String, String, String, String) -> Boolean, createRuntime: () -> R,
) = com.mindtravel.reduction.superagent.host.SuperAgentHarness(com.mindtravel.reduction.harness.tasks.QuestionStore(JdbcLedger(questionFile)),
    projects, activePhone, receiveAnswer, createRuntime)

fun TicketContext(previewSize: Int, sourcePages: com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages? = null) =
    com.mindtravel.reduction.legacy.host.TicketContext(previewSize, sourcePages) {
        com.mindtravel.reduction.harness.prompts.PromptPack.resource("workflow/read").body
    }
