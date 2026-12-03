package com.mindtravel.reduction.checks.desktopwindows.integration

import com.mindtravel.reduction.checks.desktopwindows.capture.verifyCaptureSessions
import com.mindtravel.reduction.checks.desktopwindows.capture.verifyPageSpeechDiagnostics
import com.mindtravel.reduction.checks.desktopwindows.capture.verifyRecordingOwner
import com.mindtravel.reduction.checks.desktopwindows.capture.verifyWindowsMicrophoneSelection
import com.mindtravel.reduction.checks.desktopwindows.host.WindowsPermissionSaveContract
import com.mindtravel.reduction.checks.desktopwindows.host.verifyDesktopSettingsMigration
import com.mindtravel.reduction.checks.desktopwindows.host.verifyToolPlugins
import com.mindtravel.reduction.checks.desktopwindows.host.verifyWindowsLibraryRecovery
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyPdfReading
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyPersonalCardHistory
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyHistoricalStaffMcpAuthorization
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyWorkflowPromptCards
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyWorkspacePermissions
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyAlphaXivDiscovery
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyGitHubFeedbackCards
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyPublicRepositorySources
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyStaffResearchTools
import com.mindtravel.reduction.checks.desktopwindows.pairing.verifyPhoneControlGrant
import com.mindtravel.reduction.checks.desktopwindows.pairing.verifyPhoneModelRequestClaims
import com.mindtravel.reduction.checks.desktopwindows.transport.verifyDotResponsesReconnect
import com.mindtravel.reduction.app.desktophost.http.LocalOrigin
import com.mindtravel.reduction.app.desktophost.prepareDesktopSockets



import com.mindtravel.reduction.runtime.api.text.TextPages


import java.nio.file.Files

/** Verifies desktop contracts in an isolated temporary directory. */
object RunLedgerStorageContract {
    @JvmStatic fun main(args: Array<String>) {
        prepareDesktopSockets()
        verifyRecordingOwner()
        verifyWindowsMicrophoneSelection()
        verifyCaptureSessions()
        verifyPageSpeechDiagnostics()
        verifyDotResponsesReconnect()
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
            WindowsPermissionSaveContract.verify(temp)
            check(LocalOrigin.allows(8780,"localhost:8780","http://localhost:8780"))
            check(LocalOrigin.allows(8780,"127.0.0.1:8780",null))
            check(!LocalOrigin.allows(8780,"localhost:8781",null))
            check(!LocalOrigin.allows(8780,"example.test:8780",null))
            check(!LocalOrigin.allows(8780,"localhost:8780","https://example.test"))
            verifyWorkflowPromptCards(temp)
            verifyPhoneModelRequestClaims(temp)
            verifyPhoneControlGrant(temp)
            verifyStaffResearchTools(temp)
            verifyWorkspacePermissions(temp)
            verifyWindowsLibraryRecovery(temp)
            verifyDesktopSettingsMigration(temp)
            verifyToolPlugins(temp)
            verifyPdfReading(temp)
            verifyPersonalCardHistory(temp)
            verifyAlphaXivDiscovery()
            verifyHistoricalStaffMcpAuthorization(temp)
        } finally {
            temp.deleteRecursively()
        }
    }
}
