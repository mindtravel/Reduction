package com.mindtravel.reduction.plugin.tool.support

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class IntegrationSupportTest {
    @Test
    fun parseEndpointDefaultsHttpsPort() {
        assertEquals(Endpoint("example.com", 443, true), parseEndpoint("https://example.com"))
    }

    @Test
    fun parseEndpointDefaultsHttpPort() {
        assertEquals(Endpoint("example.com", 80, false), parseEndpoint("http://example.com"))
    }

    @Test
    fun parseEndpointKeepsConfiguredPortAndDropsPath() {
        assertEquals(Endpoint("127.0.0.1", 8080, false), parseEndpoint("http://127.0.0.1:8080/path?q=1"))
    }

    @Test
    fun parseEndpointTrimsWhitespace() {
        assertEquals(Endpoint("example.com", 443, true), parseEndpoint("  https://example.com  "))
    }

    @Test
    fun parseEndpointRejectsUnsupportedScheme() {
        assertEquals(
            "地址必须以 http:// 或 https:// 开头",
            assertThrows(IllegalArgumentException::class.java) { parseEndpoint("ftp://example.com") }.message
        )
    }

    @Test
    fun parseEndpointRejectsAddressWithoutScheme() {
        assertEquals(
            "地址必须以 http:// 或 https:// 开头",
            assertThrows(IllegalArgumentException::class.java) { parseEndpoint("example.com") }.message
        )
    }

    @Test
    fun parseEndpointRejectsMalformedAddress() {
        assertEquals(
            "地址格式不对",
            assertThrows(IllegalArgumentException::class.java) { parseEndpoint("http://exa mple.com") }.message
        )
    }

    @Test
    fun parseEndpointRejectsMissingAuthority() {
        assertEquals(
            "地址格式不对",
            assertThrows(IllegalArgumentException::class.java) { parseEndpoint("https://") }.message
        )
    }

    @Test
    fun safeFailureReplacesTheProvidedSecret() {
        assertEquals(
            "token=<已隐藏> failed",
            safeFailure(IllegalStateException("token=abc123 failed"), listOf("abc123"))
        )
    }

    @Test
    fun safeFailureIgnoresBlankSecrets() {
        assertEquals("plain failure", safeFailure(IllegalStateException("plain failure"), listOf("", "  ")))
    }

    @Test
    fun safeFailureHidesQueryStrings() {
        assertEquals(
            "GET https://host/hook?… failed",
            safeFailure(IllegalStateException("GET https://host/hook?token=abc123 failed"))
        )
    }

    @Test
    fun safeFailureHidesSecretBeforeQueryString() {
        val result = safeFailure(
            IllegalStateException("fetch https://host/hook?key=topsecret failed"),
            listOf("topsecret")
        )
        assertFalse(result.contains("topsecret"))
        assertEquals("fetch https://host/hook?… failed", result)
    }

    @Test
    fun safeFailureFallsBackToClassNameForNullMessage() {
        assertEquals("RuntimeException", safeFailure(RuntimeException()))
    }

    @Test
    fun safeFailureFallsBackToClassNameForBlankMessage() {
        assertEquals("IllegalStateException", safeFailure(IllegalStateException("   ")))
    }

    @Test
    fun safeFailureTruncatesLongText() {
        val result = safeFailure(IllegalStateException("x".repeat(300)))
        assertEquals(240, result.length)
        assertEquals("x".repeat(240), result)
    }

    @Test
    fun flagAcceptsBooleanTrue() {
        assertEquals(true, JSONObject().put("confirm", true).flag("confirm"))
    }

    @Test
    fun flagAcceptsTheStringTrue() {
        assertEquals(true, JSONObject().put("confirm", "true").flag("confirm"))
    }

    @Test
    fun flagIgnoresCaseAndWhitespace() {
        assertEquals(true, JSONObject().put("confirm", " TRUE ").flag("confirm"))
    }

    @Test
    fun flagTreatsOtherStringsAsFalse() {
        assertFalse(JSONObject().put("confirm", "yes").flag("confirm"))
        assertFalse(JSONObject().put("confirm", "false").flag("confirm"))
    }

    @Test
    fun flagIsFalseWhenMissing() {
        assertFalse(JSONObject().flag("confirm"))
    }

    @Test
    fun voiceServiceChoiceKeepsTheDoubaoCredentialSealedAndSurvivesSwitching() {
        val directory = Files.createTempDirectory("voice-service").toFile()
        try {
            val target = File(directory, "integrations.json")
            val seal = { value: String ->
                "sealed-" + java.util.Base64.getEncoder().encodeToString(value.toByteArray())
            }
            val open = { value: String ->
                String(java.util.Base64.getDecoder().decode(value.removePrefix("sealed-")))
            }
            val config = IntegrationConfig(target, seal, open)
            val initial = config.voiceServiceSettings(JSONObject().put("action", "read"))
            assertEquals("separate", initial.getString("service"))
            assertEquals(0L, initial.getLong("revision"))
            assertFalse(initial.getBoolean("doubaoCredentialSet"))

            val doubao = config.voiceServiceSettings(JSONObject()
                .put("action", "save").put("revision", 0).put("service", "doubao")
                .put("doubaoVoice", "zh_female").put("credentialAction", "replace")
                .put("credential", "doubao-secret"))
            assertEquals("doubao", doubao.getString("service"))
            assertTrue(doubao.getBoolean("doubaoCredentialSet"))
            assertFalse(doubao.has("credential"))
            assertFalse(doubao.has("doubaoCredential"))
            assertEquals("doubao-secret", config.voiceService().doubaoCredential)
            val raw = target.readText()
            assertFalse(raw.contains("doubao-secret"))
            assertTrue(raw.contains("sealed-"))
            assertTrue(raw.contains(VoiceService.KEY))

            val separate = config.voiceServiceSettings(JSONObject()
                .put("action", "save").put("revision", 1).put("service", "separate")
                .put("doubaoVoice", "").put("credentialAction", "keep"))
            assertEquals("separate", separate.getString("service"))
            assertTrue(separate.getBoolean("doubaoCredentialSet"))

            val back = config.voiceServiceSettings(JSONObject()
                .put("action", "save").put("revision", 2).put("service", "doubao")
                .put("doubaoVoice", "zh_female").put("credentialAction", "keep"))
            assertEquals("doubao", back.getString("service"))
            assertEquals("doubao-secret", config.voiceService().doubaoCredential)

            assertThrows(IllegalArgumentException::class.java) {
                config.voiceServiceSettings(JSONObject()
                    .put("action", "save").put("revision", 2).put("service", "separate")
                    .put("credentialAction", "keep"))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun handWrittenVersionOneSampleKeepsEveryEntryWhenOneIsSaved() {
        val sample = File(requireNotNull(javaClass.getResource("/integrations-v1.json")).toURI())
        val directory = Files.createTempDirectory("integrations-sample").toFile()
        try {
            val target = File(directory, "integrations.json").apply { sample.copyTo(this) }
            val config = IntegrationConfig(target, { it }, { it })
            assertEquals("https://api.example", config.localApi("search").endpoint)
            assertEquals(2L, config.localApi("search").revision)
            val zhihu = config.integrationSettings(JSONObject().put("id", "zhihu").put("action", "read"))
            val zhihuKeys = (0 until zhihu.getJSONArray("fields").length())
                .map { zhihu.getJSONArray("fields").getJSONObject(it).getString("key") }
            assertEquals(listOf("ZHIHU_FEED_URL", "ZHIHU_COOKIE"), zhihuKeys)
            assertThrows(IllegalStateException::class.java) {
                config.integrationSettings(JSONObject().put("id", "email").put("action", "read"))
            }
            assertThrows(IllegalStateException::class.java) {
                config.integrationSettings(JSONObject().put("id", "wechat").put("action", "read"))
            }

            config.alphaXivSettings(JSONObject().put("action", "save").put("key", "abc"))

            val saved = JSONObject(target.readText())
            assertEquals("https://mail.example/send", saved.getString("EMAIL_API_URL"))
            assertEquals("https://wechat.example/hook", saved.getString("WECHAT_WEBHOOK_URL"))
            assertEquals("http://127.0.0.1:8788/v1/responses",
                saved.getJSONObject("local-api.v1.dot").getString("endpoint"))
            assertEquals("https://api.example", saved.getJSONObject("local-api.v1.search").getString("endpoint"))
            assertEquals("abc", saved.getString(IntegrationConfig.ALPHAXIV_KEY))
            assertFalse(saved.has("schema"))
        } finally {
            directory.deleteRecursively()
        }
    }
}
