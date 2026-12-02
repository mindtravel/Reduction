package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.logging.runtimeadapter.RecordedDiagnostics

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.host.SuperAgentWorkspaceHost
import org.json.JSONObject
import java.io.File

/** Opens the desktop SQLite stores used by production task hosts. */
fun WorkOrders(file: File) = com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders(JdbcLedger(file))
fun ManagementJournal(directory: File) = com.mindtravel.reduction.plugin.harness.legacy.host.management.ManagementJournal(JdbcLedger(directory.resolve("management.sqlite3")))
fun ChiefTickets(directory: File, diagnostics: () -> DiagnosticLog? = { DiagnosticLog.current },
                 deliverDiagnostic: (DiagnosticLog, JSONObject) -> JSONObject? = { log, event -> log.publish(event) },
                 topics: com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketTopics = com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketTopics(),
                 artifacts: (JSONObject) -> com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceArtifactAccess? = { null }) =
    com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets.open(directory, JdbcLedger(directory.resolve("tickets.sqlite3")),
        { diagnostics()?.let { RecordedDiagnostics(it, deliverDiagnostic) } }, topics, artifacts)

fun <R : SuperAgentWorkspaceHost> SuperAgentHarness(
    questionFile: File, projects: () -> List<String>, activePhone: () -> String?,
    receiveAnswer: (String, String, String, String) -> Boolean, createRuntime: () -> R,
) = com.mindtravel.reduction.plugin.harness.superagent.host.SuperAgentHarness(com.mindtravel.reduction.plugin.harness.shared.QuestionStore(JdbcLedger(questionFile)),
    projects, activePhone, receiveAnswer, createRuntime)

fun TicketContext(previewSize: Int, sourcePages: com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages? = null) =
    com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext(previewSize, sourcePages) {
        com.mindtravel.reduction.plugin.skill.PromptPack.resource("workflow/read").body
    }
