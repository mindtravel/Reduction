package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.app.desktop.DesktopSettings

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.settings.storage.LibrarySettings
import com.mindtravel.reduction.core.model.settings.ModelApi
import com.mindtravel.reduction.personal.PersonalStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopPreviewDeepSeekTest {
    @get:Rule val temporary = TemporaryFolder()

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
