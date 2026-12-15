package com.mindtravel.reduction.checks.desktopwindows.integration

import com.mindtravel.reduction.checks.desktopwindows.capture.verifyCaptureSessions
import com.mindtravel.reduction.checks.desktopwindows.capture.verifyPageSpeechDiagnostics
import com.mindtravel.reduction.checks.desktopwindows.capture.verifyRecordingOwner
import com.mindtravel.reduction.checks.desktopwindows.capture.verifyWindowsMicrophoneSelection
import com.mindtravel.reduction.checks.desktopwindows.host.verifyDesktopSettingsMigration
import com.mindtravel.reduction.checks.desktopwindows.host.verifyToolPlugins
import com.mindtravel.reduction.checks.desktopwindows.host.verifyWindowsLibraryRecovery
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyPdfReading
import com.mindtravel.reduction.checks.desktopwindows.integration.cards.verifyPersonalCardHistory
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyWorkflowPromptCards
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyWorkspacePermissions
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyAlphaXivDiscovery
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyGitHubFeedbackCards
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyPublicRepositorySources
import com.mindtravel.reduction.checks.desktopwindows.integrations.verifyWorkerResearchTools
import com.mindtravel.reduction.checks.desktopwindows.pairing.verifyPhoneControlGrant
import com.mindtravel.reduction.checks.desktopwindows.pairing.verifyPhoneModelRequestClaims
import com.mindtravel.reduction.app.desktophost.http.LocalOrigin
import com.mindtravel.reduction.app.desktophost.prepareDesktopSockets
import com.mindtravel.reduction.runtime.api.text.TextPages
import com.mindtravel.reduction.plugin.skill.PromptSources
import org.junit.After
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunLedgerStorageTest {
    @get:Rule val temporary = TemporaryFolder()

    @After fun clearPromptSources() = PromptSources.clear()

    @Test fun recordingOwner() = verifyRecordingOwner()

    @Test fun windowsMicrophoneSelection() = verifyWindowsMicrophoneSelection()

    @Test fun captureSessions() = verifyCaptureSessions()

    @Test fun pageSpeechDiagnostics() = verifyPageSpeechDiagnostics()

    @Test fun publicRepositorySources() = verifyPublicRepositorySources()

    @Test fun textPages() {
        val firstPage = "字".repeat(3999) + "🌠"
        check(TextPages(firstPage).count == 1)
        val pages = TextPages(firstPage + "末页")
        check(pages.count == 2 && pages.read(0) == firstPage && pages.read(1) == "末页")
        check(runCatching { pages.read(Int.MAX_VALUE) }.isFailure)
        check(TextPages("").read(0).isEmpty())
    }

    @Test fun gitHubFeedbackCards() = verifyGitHubFeedbackCards(temporary.newFolder())

    @Test fun localOrigin() {
        check(LocalOrigin.allows(8780, "localhost:8780", "http://localhost:8780"))
        check(LocalOrigin.allows(8780, "127.0.0.1:8780", null))
        check(!LocalOrigin.allows(8780, "localhost:8781", null))
        check(!LocalOrigin.allows(8780, "example.test:8780", null))
        check(!LocalOrigin.allows(8780, "localhost:8780", "https://example.test"))
    }

    @Test fun workflowPromptCards() = verifyWorkflowPromptCards(temporary.newFolder())

    @Test fun phoneModelRequestClaims() = verifyPhoneModelRequestClaims(temporary.newFolder())

    @Test fun phoneControlGrant() = verifyPhoneControlGrant(temporary.newFolder())

    @Test fun workerResearchTools() = verifyWorkerResearchTools(temporary.newFolder())

    @Test fun workspacePermissions() = verifyWorkspacePermissions(temporary.newFolder())

    @Test fun windowsLibraryRecovery() = verifyWindowsLibraryRecovery(temporary.newFolder())

    @Test fun desktopSettingsMigration() = verifyDesktopSettingsMigration(temporary.newFolder())

    @Test fun toolPlugins() = verifyToolPlugins(temporary.newFolder())

    @Test fun pdfReading() = verifyPdfReading(temporary.newFolder())

    @Test fun personalCardHistory() = verifyPersonalCardHistory(temporary.newFolder())

    @Test fun alphaXivDiscovery() = verifyAlphaXivDiscovery()

    companion object {
        @JvmStatic
        @BeforeClass
        fun prepareSockets() = prepareDesktopSockets()
    }
}
