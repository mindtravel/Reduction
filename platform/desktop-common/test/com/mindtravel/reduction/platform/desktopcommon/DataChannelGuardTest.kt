package com.mindtravel.reduction.platform.desktopcommon

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DataChannelGuardTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun channel(value: String?) =
        dataChannelFromEnvironment { if (it == CHANNEL_ENVIRONMENT_VARIABLE) value else null }

    @Test
    fun anUnsetChannelUsesRealData() {
        assertEquals(DataChannel.PERSONAL, dataChannelFromEnvironment { null })
    }

    @Test
    fun aBlankChannelUsesRealData() {
        assertEquals(DataChannel.PERSONAL, channel(""))
        assertEquals(DataChannel.PERSONAL, channel("   "))
    }

    @Test
    fun previewIsParsedCaseInsensitively() {
        assertEquals(DataChannel.PREVIEW, channel("preview"))
        assertEquals(DataChannel.PREVIEW, channel("Preview"))
    }

    @Test
    fun realDataChannelsAreParsed() {
        assertEquals(DataChannel.PERSONAL, channel("personal"))
        assertEquals(DataChannel.PERSONAL, channel("self"))
        assertEquals(DataChannel.PERSONAL, channel("beta"))
        assertEquals(DataChannel.PERSONAL, channel("stable"))
    }

    @Test
    fun anUnknownChannelIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) { channel("preveiw") }
        assertTrue(error.message!!.contains("preveiw"))
        assertTrue(error.message!!.contains(CHANNEL_ENVIRONMENT_VARIABLE))
    }

    @Test
    fun previewRejectsTheDefaultDataDirectory() {
        val defaults = defaults()
        val error = assertThrows(IllegalStateException::class.java) {
            verify(defaults, dataDir = defaults.data, configDir = temporary.newFolder("isolated-config"))
        }
        assertTrue(error.message!!.contains(DATA_DIRECTORY_VARIABLE))
        assertTrue(error.message!!.contains(defaults.data.absolutePath))
    }

    @Test
    fun previewRejectsADataDirectoryInsideTheDefault() {
        val defaults = defaults()
        val nested = File(defaults.data, "cards").apply { mkdirs() }
        val error = assertThrows(IllegalStateException::class.java) {
            verify(defaults, dataDir = nested, configDir = temporary.newFolder("isolated-config"))
        }
        assertTrue(error.message!!.contains(DATA_DIRECTORY_VARIABLE))
    }

    @Test
    fun previewRejectsADataDirectoryContainingTheDefault() {
        val defaults = defaults()
        assertThrows(IllegalStateException::class.java) {
            verify(defaults, dataDir = defaults.root, configDir = temporary.newFolder("isolated-config"))
        }
    }

    @Test
    fun previewRejectsTheDefaultConfigDirectory() {
        val defaults = defaults()
        val error = assertThrows(IllegalStateException::class.java) {
            verify(defaults, dataDir = temporary.newFolder("isolated-data"), configDir = defaults.config)
        }
        assertTrue(error.message!!.contains(CONFIG_DIRECTORY_VARIABLE))
        assertTrue(error.message!!.contains(defaults.config.absolutePath))
    }

    @Test
    fun previewAllowsFullyIsolatedDirectories() {
        val defaults = defaults()
        assertTrue(
            verify(
                defaults,
                dataDir = temporary.newFolder("isolated-data"),
                configDir = temporary.newFolder("isolated-config"),
            ),
        )
    }

    @Test
    fun previewRejectsADataDirectorySymlinkedToTheDefault() {
        val defaults = defaults()
        val link = File(temporary.root, "linked-data")
        try {
            Files.createSymbolicLink(link.toPath(), defaults.data.toPath())
        } catch (_: Exception) {
            assumeTrue("Symbolic links are not supported here", false)
        }
        val error = assertThrows(IllegalStateException::class.java) {
            verify(defaults, dataDir = link, configDir = temporary.newFolder("isolated-config"))
        }
        assertTrue(error.message!!.contains(DATA_DIRECTORY_VARIABLE))
    }

    @Test
    fun previewRejectsADotDotPathResolvingToTheDefault() {
        val defaults = defaults()
        val sneaky = File(defaults.root, "unused/../${defaults.data.name}")
        val error = assertThrows(IllegalStateException::class.java) {
            verify(defaults, dataDir = sneaky, configDir = temporary.newFolder("isolated-config"))
        }
        assertTrue(error.message!!.contains(DATA_DIRECTORY_VARIABLE))
    }

    @Test
    fun previewHandlesMissingIsolatedDirectories() {
        val defaults = defaults()
        assertTrue(
            verify(
                defaults,
                dataDir = File(defaults.root, "missing/data"),
                configDir = File(defaults.root, "missing/config"),
            ),
        )
    }

    @Test
    fun previewRejectsAMissingDirectoryAtTheDefaultLocation() {
        val root = temporary.newFolder("missing-defaults")
        val defaults = Defaults(
            root = root,
            data = File(root, "real-data"),
            config = File(root, "real-config"),
        )
        val error = assertThrows(IllegalStateException::class.java) {
            verify(defaults, dataDir = defaults.data, configDir = defaults.config)
        }
        assertTrue(error.message!!.contains(DATA_DIRECTORY_VARIABLE))
    }

    @Test
    fun personalAllowsTheDefaultDataDirectory() {
        val defaults = defaults()
        assertTrue(
            verifyDataDirectories(
                channel = DataChannel.PERSONAL,
                dataDir = defaults.data,
                configDir = defaults.config,
                defaultDataDir = defaults.data,
                defaultConfigDir = defaults.config,
            ),
        )
    }

    private data class Defaults(val root: File, val data: File, val config: File)

    private fun defaults(): Defaults {
        val root = temporary.newFolder("defaults")
        val data = File(root, "real-data").apply { mkdirs() }
        val config = File(root, "real-config").apply { mkdirs() }
        return Defaults(root, data, config)
    }

    private fun verify(defaults: Defaults, dataDir: File, configDir: File): Boolean =
        verifyDataDirectories(
            channel = DataChannel.PREVIEW,
            dataDir = dataDir,
            configDir = configDir,
            defaultDataDir = defaults.data,
            defaultConfigDir = defaults.config,
        )
}
