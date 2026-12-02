package com.mindtravel.reduction.checks.desktopwindows.integration

import com.mindtravel.reduction.checks.desktopwindows.capture.verifyCaptureSessions
import com.mindtravel.reduction.checks.desktopwindows.capture.verifyPageSpeechDiagnostics
import com.mindtravel.reduction.checks.desktopwindows.capture.verifyRecordingOwner
import com.mindtravel.reduction.checks.desktopwindows.capture.verifyWindowsMicrophoneSelection
import com.mindtravel.reduction.checks.desktopwindows.host.WindowsPermissionSaveContract
import com.mindtravel.reduction.checks.desktopwindows.host.execution.verifyStaffExecutorBinding
import com.mindtravel.reduction.checks.desktopwindows.host.verifyDesktopSettingsMigration
import com.mindtravel.reduction.checks.desktopwindows.host.verifyToolPlugins
import com.mindtravel.reduction.checks.desktopwindows.host.verifyWindowsLibraryRecovery
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyArchivedCardCutover
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyCardOrganization
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyCardReadReferences
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyChiefCardExchange
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyManagedCardOperations
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyPdfReading
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyPersonalCardHistory
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyChiefCancellationDiagnostics
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyChiefNetworkRetry
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyChiefNotificationDiagnosticSet
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyChiefNotifications
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyChiefResponses
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyHistoricalStaffMcpAuthorization
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyLegacyOrderReads
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyLongEvidenceRead
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyMaterialTicketReuse
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyRecords
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyReviewSuccessor
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyStaffDeliveries
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyWorkflowPromptCards
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyWorkspacePermissions
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyWorkspaceSourcePages
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyAlphaXivDiscovery
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyGitHubFeedbackCards
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyPaperReceipt
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyPublicRepositorySources
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyStaffResearchTools
import com.mindtravel.reduction.checks.desktopwindows.pairing.PhoneStaffDirectoryContract
import com.mindtravel.reduction.checks.desktopwindows.pairing.verifyPhoneControlGrant
import com.mindtravel.reduction.checks.desktopwindows.pairing.verifyPhoneModelRequestClaims
import com.mindtravel.reduction.checks.desktopwindows.support.testAgentRuns
import com.mindtravel.reduction.checks.desktopwindows.transport.verifyDotResponsesReconnect
import com.mindtravel.reduction.app.desktophost.http.LocalOrigin
import com.mindtravel.reduction.app.desktophost.host.execution.LocalShell
import com.mindtravel.reduction.app.desktophost.prepareDesktopSockets



import com.mindtravel.reduction.runtime.api.text.TextPages

import com.mindtravel.reduction.data.storage.JdbcLedger

import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import com.mindtravel.reduction.data.storage.RunLedgerDatabase
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.harness.legacy.core.SshStaffExecutor
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRunMonitor
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import java.io.File
import java.nio.file.Files

/** Verifies desktop contracts and exercises the production ledger in an isolated SQLite database. */
object RunLedgerStorageContract {
    @JvmStatic fun main(args: Array<String>) {
        prepareDesktopSockets()
        verifyRecordingOwner()
        verifyWindowsMicrophoneSelection()
        verifyCaptureSessions()
        verifyPageSpeechDiagnostics()
        verifyDotResponsesReconnect()
        verifyChiefResponses()
        verifyChiefNetworkRetry()
        verifyPublicRepositorySources()
        val firstPage = "字".repeat(3999) + "🌠"
        check(TextPages(firstPage).count == 1)
        val pages = TextPages(firstPage + "末页")
        check(pages.count == 2 && pages.read(0) == firstPage && pages.read(1) == "末页")
        check(runCatching { pages.read(Int.MAX_VALUE) }.isFailure)
        check(TextPages("").read(0).isEmpty())
        val temp = Files.createTempDirectory("reduction-ledger").toFile()
        try {
            verifyGitHubFeedbackCards(temp)
            verifyStaffExecutorBinding(temp)
            WindowsPermissionSaveContract.verify(temp)
            check(LocalOrigin.allows(8780,"localhost:8780","http://localhost:8780"))
            check(LocalOrigin.allows(8780,"127.0.0.1:8780",null))
            check(!LocalOrigin.allows(8780,"localhost:8781",null))
            check(!LocalOrigin.allows(8780,"example.test:8780",null))
            check(!LocalOrigin.allows(8780,"localhost:8780","https://example.test"))
            verifyWorkflowPromptCards(temp)
            verifyChiefNotifications(temp)
            verifyRecords(temp)
            verifyChiefCancellationDiagnostics(temp)
            verifyChiefNotificationDiagnosticSet(temp)
            verifyPhoneModelRequestClaims(temp)
            verifyPhoneControlGrant(temp)
            PhoneStaffDirectoryContract.main(emptyArray())
            verifyLegacyOrderReads(temp)
            verifyMaterialTicketReuse(temp)
            verifyLongEvidenceRead()
            verifyCardOrganization(temp)
            verifyCardReadReferences(temp)
            verifyStaffResearchTools(temp)
            verifyWorkspacePermissions(temp)
            verifyManagedCardOperations(temp)
            verifyWindowsLibraryRecovery(temp)
            verifyDesktopSettingsMigration(temp)
            verifyToolPlugins(temp)
            verifyWorkspaceSourcePages(temp)
            verifyReviewSuccessor(temp)
            verifyPdfReading(temp)
            verifyPersonalCardHistory(temp)
            verifyStaffDeliveries(temp)
            verifyArchivedCardCutover(temp)
            verifyChiefCardExchange(temp)
            verifyPaperReceipt(temp)
            verifyAlphaXivDiscovery()
            verifyHistoricalStaffMcpAuthorization(temp)
            val json = File(temp, "agent-runs.json")
            val sqlite = JdbcLedger(File(temp, "harness.sqlite3"))
            var interruptBeforeCommit = false
            val connection = object : LedgerConnection {
                override fun <T> transaction(work: (LedgerSql) -> T): T = sqlite.transaction { db ->
                    val value = work(db)
                    if (interruptBeforeCommit) {
                        interruptBeforeCommit = false
                        error("simulated process loss before commit")
                    }
                    value
                }
            }
            fun open() = AgentRuns(RunLedgerDatabase(connection), File(temp, "agent-runs.events"))
            verifyExplicitSnapshot(File(temp, "snapshot").apply { mkdir() })
            val first = open()
            verifyLiveLedger(File(temp, "live-case").apply { mkdir() })
            val source = first.add("inspect", "project", "/project", "Inspect the attachment",
                projectId = "project", criteria = listOf("Read the attachment"))
            first.end(source, AgentRuns.REVIEW)
            val originalVersion = source.deliveryRevision
            val proof = first.add("check", "project", "/project", "Verify the attachment", projectId = "project",
                taskOf = source.number, evidenceItem = 1, evidenceRevision = originalVersion)
            proof.evidenceRefs = mapOf("tool/read" to "Attachment verified")
            first.end(proof, AgentRuns.DONE)
            // A leftover JSON file never participates in SQLite recovery.
            json.writeText("{")
            val resumed = open()
            check(resumed.unfinished().isEmpty() && resumed.authorityId == first.authorityId)
            val target = requireNotNull(resumed.find(source.number))
            check(target.deliveryRevision == originalVersion)
            val monitor = offlineMonitor(resumed)
            monitor.poll(AppSettings())
            val evidenceKey = "tool/supplement/${proof.number}/read"
            check(target.deliveryRevision == originalVersion + 1)
            check(target.evidenceRefs.getValue(evidenceKey).contains("Attachment verified"))
            monitor.poll(AppSettings())
            val saved = open()
            check(saved.find(source.number)?.deliveryRevision == target.deliveryRevision)
            val stale = open()
            val head = saved.add("current", "project", "/project", "Current task")
            check(runCatching { stale.add("stale", "project", "/project", "Stale write") }.isFailure)
            interruptBeforeCommit = true
            check(runCatching { saved.add("interrupted", "project", "/project", "Interrupted write") }.isFailure)
            val restored = open()
            check(restored.latest()?.number == head.number && restored.latest()?.launcherId == "current")
            check(restored.all().size == 3 && restored.find(source.number)?.evidenceRefs?.containsKey(evidenceKey) == true)
            println("SQLite persisted current runs, replayed queued evidence once and rejected stale or interrupted writes")
        } finally {
            temp.deleteRecursively()
        }
    }
    private fun verifyExplicitSnapshot(dir: File) {
        val json = File(dir, "agent-runs.json")
        val ledger = testAgentRuns(File(dir, "harness.sqlite3"))
        val assigned = ledger.add("once", "project", "/project", "Keep the committed task")
        check(!json.exists()) { "Normal commits must not publish a second ledger" }
        val snapshot = ledger.exportSnapshot()
        check(snapshot.getJSONArray("runs").getJSONObject(0).getInt("number") == assigned.number)
        snapshot.getJSONArray("runs").getJSONObject(0).put("task", "edited diagnostic copy")
        check(testAgentRuns(File(dir, "harness.sqlite3")).find(assigned.number)?.task == "Keep the committed task")
        check(!json.exists())
    }

    private fun offlineMonitor(ledger: AgentRuns) = AgentRunMonitor(
        { SshStaffExecutor(LocalShell(), PcProfile("", user = "")) { error("Unexpected launcher use") } },
        { error("Unexpected workspace script use") }, ledger, AgentWorkflow()
    )

    private fun verifyLiveLedger(dir: File) {
        val export = File(dir, "agent-runs.json")
        fun open() = AgentRuns(RunLedgerDatabase(JdbcLedger(File(dir, "runs.db"))), File(dir, "events"))
        val ledger = open()
        val run = ledger.add("open", "project", "/project", "work")
        ledger.end(run, AgentRuns.FAILED)
        export.writeText("obsolete export")
        val restored = open()
        check(restored.find(run.number)?.outcome == AgentRuns.FAILED)
        check(restored.deferFailure(run.number, "等输入文件"))
        export.writeText("obsolete export")
        check(open().find(run.number)?.recoveryBlock == "等输入文件")
    }
}
