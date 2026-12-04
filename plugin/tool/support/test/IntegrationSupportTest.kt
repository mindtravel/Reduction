package com.mindtravel.reduction.plugin.tool.support

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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
    fun handWrittenVersionOneSampleKeepsEveryEntryWhenOneIsSaved() {
        val sample = File(requireNotNull(javaClass.getResource("/integrations-v1.json")).toURI())
        val directory = Files.createTempDirectory("integrations-sample").toFile()
        try {
            val target = File(directory, "integrations.json").apply { sample.copyTo(this) }
            val config = IntegrationConfig(target, { it }, { it })
            assertEquals("https://mail.example/send", config.get("EMAIL_API_URL"))
            assertEquals("https://api.example", config.localApi("search").endpoint)
            assertEquals(2L, config.localApi("search").revision)

            config.alphaXivSettings(JSONObject().put("action", "save").put("key", "abc"))

            val saved = JSONObject(target.readText())
            assertEquals("https://mail.example/send", saved.getString("EMAIL_API_URL"))
            assertEquals(3L, saved.getLong("integration-revision.v1.email"))
            assertEquals("https://api.example", saved.getJSONObject("local-api.v1.search").getString("endpoint"))
            assertEquals("abc", saved.getString(IntegrationConfig.ALPHAXIV_KEY))
            assertEquals(1, saved.getInt("schema"))
        } finally {
            directory.deleteRecursively()
        }
    }
}
