package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.plugin.tool.support.VoiceService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.File
import java.nio.file.Files

/**
 * The real writer behind the voice-service settings route, with the real AES/GCM sealing and a
 * temporary config directory. Reopening with a fresh reader is the next application start.
 */
class VoiceServicePersistenceTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(10)

    @Test
    fun choosingRealtimeWritesASealedChoiceTheNextStartCanRead() {
        val directory = Files.createTempDirectory("voice-service-real").toFile()
        try {
            val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val cipher = SettingsCipher(key)
            val target = File(directory, "integrations.json")
            val config = IntegrationConfig(target, cipher::seal, cipher::open)

            val saved = config.voiceServiceSettings(JSONObject().put("action", "save").put("revision", 0)
                .put("service", "doubao").put("doubaoVoice", "zh_female_bigtts")
                .put("credentialAction", "replace").put("credential", "doubao-only-secret"))
            assertEquals("doubao", saved.getString("service"))
            assertEquals(1L, saved.getLong("revision"))
            assertTrue(saved.getBoolean("doubaoCredentialSet"))
            assertTrue(target.isFile)
            val raw = target.readText()
            assertTrue("the record must be written", raw.contains(VoiceService.KEY))
            assertFalse("the key must be sealed at rest", raw.contains("doubao-only-secret"))

            val reopened = IntegrationConfig(target, cipher::seal, cipher::open)
            assertEquals("doubao", reopened.voiceService().service)
            assertEquals("doubao-only-secret", reopened.voiceService().doubaoCredential)
            assertEquals("zh_female_bigtts", reopened.voiceService().doubaoVoice)
        } finally {
            directory.deleteRecursively()
        }
    }
}
