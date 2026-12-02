package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.app.desktophost.host.DesktopSettings

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.data.storage.library.PersonalStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopPreviewDeepSeekTest {
    @get:Rule val temporary = TemporaryFolder()

    @Before fun requireWindowsHost() {
        assumeTrue("needs a Windows host: DPAPI settings key", File.separatorChar == '\\')
    }

    @Test fun runtimeFollowsSavedAssistantConfigurationAfterEditingClearingAndReopening() {
        val data = temporary.newFolder("data")
        val config = temporary.newFolder("config")
        val settings = DesktopSettings(config, LibrarySettings(PersonalStore(JdbcLedger(File(data,"personal.sqlite3")))))
        for (key in listOf("first-test-value", "replacement-test-value", "")) {
            val original = settings.loadForEdit()
            val api = ModelApi("https://example.invalid/v1", "fixture-model", key)
            val assistant = original.roleModels.assistant.copy(plugin="deepseek",apis=original.roleModels.assistant.apis + ("deepseek" to api))
            settings.save(original.copy(roleModels=original.roleModels.copy(assistant=assistant)), original)
            val reopened = DesktopSettings.openExisting(config, data)
            assertEquals(api, reopened.loadForEdit().roleModels.assistant.api())
            assertEquals(api, reopened.load().roleModels.assistant.api())
            assertEquals(key.isEmpty(), reopened.load().missingAssistantApi)
        }
    }
}
