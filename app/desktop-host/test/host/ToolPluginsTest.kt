package com.mindtravel.reduction.app.desktophost.host

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class ToolPluginsTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun config() = temporary.newFolder("config")

    private fun plugins(config: File) = ToolPlugins(config)

    private fun enableTailscale(plugins: ToolPlugins) =
        plugins.settings(JSONObject().put("id", "tailscale").put("enabled", true))

    private fun file(config: File) = File(config, "tool-plugins.json")

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun receiptHashes(config: File): Set<String> =
        File(config, "plugin-configuration-receipts/v1/native-plugin-overrides").walkTopDown()
            .filter { it.isFile && it.name == "intent.json" }
            .map { JSONObject(it.readText()).getString("configurationSha256") }
            .toSet()

    @Test fun anAbsentFileHasNoOverridesAndIsNotCreatedByReading() {
        val config = config()

        assertFalse(plugins(config).permits("tailscale_status"))
        assertFalse(file(config).exists())
    }

    @Test fun anEmptyFileReadsAsNoOverridesAndIsLeftUntouched() {
        val config = config()
        val file = file(config).apply { writeText("") }
        val before = file.readBytes()

        assertFalse(plugins(config).permits("tailscale_status"))
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun invalidJsonReadsAsNoOverridesAndIsLeftUntouched() {
        val config = config()
        val file = file(config).apply { writeText("{ not json") }
        val before = file.readBytes()

        assertFalse(plugins(config).permits("tailscale_status"))
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun oneBadArrayEntryIsSkippedAndTheGoodOnesSurvive() {
        val config = config()
        val file = file(config).apply { writeText("""["tailscale",7,"zhihu"]""") }
        val before = file.readBytes()
        val plugins = plugins(config)

        assertTrue(plugins.permits("tailscale_status"))
        // zhihu is on by default; its presence in the override list turns it off.
        assertFalse(plugins.permits("zhihu"))
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun aHandWrittenPreviousReleaseArrayKeepsItsOverrides() {
        val config = config()
        // Hand-written version-1 sample: the whole document is a bare array.
        file(config).writeText("""["tailscale","zhihu"]""")
        val plugins = plugins(config)

        assertTrue(plugins.permits("tailscale_status"))
        assertFalse(plugins.permits("zhihu"))
    }

    @Test fun aSaveKeepsTheArrayShapeEveryReleaseReads() {
        val config = config()
        // Hand-written previous-release sample: the whole document is a bare array.
        val file = file(config).apply { writeText("""["tailscale","zhihu"]""") }
        val plugins = plugins(config)
        assertTrue(plugins.permits("tailscale_status"))
        assertFalse(plugins.permits("zhihu"))

        enableTailscale(plugins)

        // The reader in 1.0.160 and earlier is JSONArray(file.readText()).
        val overrides = JSONArray(file.readText())
        assertEquals(setOf("tailscale", "zhihu"), (0 until overrides.length()).map(overrides::getString).toSet())
        val restored = plugins(config)
        assertTrue(restored.permits("tailscale_status"))
        assertFalse(restored.permits("zhihu"))
    }

    @Test fun savingOverAnUnusableFileKeepsTheOriginalBytesInABackup() {
        val config = config()
        val file = file(config).apply { writeText("{ not json") }
        val before = file.readBytes()

        enableTailscale(plugins(config))

        val backups = config.listFiles().orEmpty().filter { it.name.startsWith("tool-plugins.json.unreadable-") }
        assertEquals(1, backups.size)
        assertArrayEquals(before, backups.single().readBytes())
        assertTrue(JSONArray(file.readText()).length() > 0)
        assertTrue(plugins(config).permits("tailscale_status"))
    }

    @Test fun theConfigurationReceiptHashesTheExactBytesOnDisk() {
        val config = config()
        val file = file(config)

        enableTailscale(plugins(config))

        assertTrue(JSONArray(file.readText()).length() > 0)
        assertTrue(receiptHashes(config).contains(digest(file.readBytes())))
    }
}
