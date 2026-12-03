package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.config.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopSettingsEnvironmentCredentialTest {
    private fun profile(base: String, key: String) =
        RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(base, "fixture-model", key)))

    private fun settings(apiKey: String, assistant: RoleModelProfile, chief: RoleModelProfile, staff: RoleModelProfile) =
        AppSettings(apiKey = apiKey, roleModels = RoleModels(assistant, chief, staff))

    @Test fun fillsOnlyMissingOfficialDeepSeekCredentials() {
        val saved = settings("", profile("https://api.deepseek.com", ""),
            profile("https://api.deepseek.com", "saved-chief"), profile("https://example.invalid/v1", ""))
        val actual = environmentCredential(saved, "environment-key")
        assertEquals("environment-key", actual.apiKey)
        assertEquals("environment-key", actual.roleModels.assistant.apis.getValue("deepseek").key)
        assertEquals("saved-chief", actual.roleModels.chief.apis.getValue("deepseek").key)
        assertEquals("", actual.roleModels.staff.apis.getValue("deepseek").key)
    }

    @Test fun keepsSavedBaseKeyAndDoesNothingWithoutEnvironmentValue() {
        val saved = settings("saved-voice", profile("https://api.deepseek.com", ""),
            profile("https://api.deepseek.com", ""), profile("https://api.deepseek.com", ""))
        assertEquals("saved-voice", environmentCredential(saved, "environment-key").apiKey)
        assertEquals(saved, environmentCredential(saved, ""))
    }
}
