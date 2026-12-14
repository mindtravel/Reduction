package com.mindtravel.reduction.app.desktophost.host

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ToolPluginsTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun config() = temporary.newFolder("config")
    private fun plugins(config: File) = ToolPlugins(config)

    @Test fun oldSwitchFileIsIgnoredAndNeverRead() {
        val config = config()
        val legacy = File(config, "tool-plugins.json").apply { writeText("""["zhihu"]""") }
        val before = legacy.readBytes()
        val plugins = plugins(config)
        assertTrue(plugins.permits("zhihu"))
        assertTrue(plugins.permits("zhihu_cli"))
        assertArrayEquals(before, legacy.readBytes())
        assertFalse(File(config, "pen-settings.json").exists())
    }

    @Test fun anInstalledPluginCannotBeHiddenByAnOldSwitchRequest() {
        val plugins = plugins(config())
        val failure = runCatching { plugins.settings(JSONObject().put("id", "zhihu").put("enabled", false)) }
        assertTrue(failure.isFailure)
        assertTrue(plugins.permits("zhihu"))
    }

    @Test fun autoStartPersistsInOneReceiptedDocument() {
        val config = config()
        val plugins = plugins(config)
        assertFalse(plugins.annotationAccess().autoStart)
        plugins.settings(JSONObject().put("id", "pen-input").put("autoStart", true))
        val file = File(config, "pen-settings.json")
        assertTrue(file.isFile)
        assertTrue(JSONObject(file.readText()).getBoolean("autoStart"))
        assertTrue(plugins(config).annotationAccess().autoStart)
        plugins.settings(JSONObject().put("id", "pen-input").put("autoStart", false))
        assertFalse(plugins(config).annotationAccess().autoStart)
    }
}
