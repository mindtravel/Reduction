package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.mindtravel.reduction.app.desktophost.host.DesktopPreviewProfile
import com.mindtravel.reduction.app.desktophost.host.DesktopSettings
import java.io.File
import java.sql.DriverManager

class DesktopPreviewProfileTest {
    @Rule @JvmField val temp = TemporaryFolder()

    @Before fun requireWindowsHost() {
        assumeTrue("needs a Windows host: DPAPI settings key and LOCALAPPDATA preview path", File.separatorChar == '\\')
    }

    @Test fun copiesCommittedWalCardsAndResealsSettingsIntoIndependentProfile() {
        val sourceData = temp.newFolder("source-data")
        val sourceConfig = temp.newFolder("source-config")
        val path = File(sourceData, "personal.sqlite3")
        val source = store(sourceData)
        val preferences = LibrarySettings(source)
        val device = DesktopSettings(sourceConfig, preferences)
        val original = device.loadForEdit()
        val assistant = original.roleModels.assistant
        val desired = original.copy(
            assistantName = "Preview fixture",
            agentDirectories = listOf(AgentDirectory("/fixture", WorkspacePermission.WRITE, projectId = "fixture")),
            roleModels = original.roleModels.copy(assistant = assistant.copy(
                plugin = "deepseek", apis = assistant.apis + ("deepseek" to
                    ModelApi("https://api.deepseek.com", "deepseek-chat", "fixture-secret"))
            ))
        )
        device.save(desired, original)
        val card = Card(CardId.new(), "Fixture card", document = "Original")
        val target = File(temp.root, "preview")
        val arguments = arrayOf(target.path, sourceData.path, sourceConfig.path)
        val attachment = DriverManager.getConnection("jdbc:sqlite:" + path.absolutePath).use { wal ->
            wal.createStatement().use { sql ->
                sql.execute("PRAGMA journal_mode=WAL")
                sql.execute("PRAGMA wal_autocheckpoint=0")
                sql.executeQuery("SELECT id FROM personal_library").use { rows -> assertTrue(rows.next()) }
            }
            source.transaction {
                put(card)
                put(PersonalMessage(MessageId.new(), "user", "Private history", 1L))
                setMeta("sync.phone", "private-pairing")
            }
            val ref = source.attach(card.id, "fixture.txt", "text/plain", "real bytes".byteInputStream())
            assertTrue("Fixture must retain WAL frames", File(sourceData, "personal.sqlite3-wal").length() > 32)
            DesktopPreviewProfile.main(arguments)
            ref
        }
        val imported = store(File(target, "data"))
        val importedConfig = File(target, "config")
        assertNotEquals(source.libraryId, imported.libraryId)
        assertEquals(source.card(card.id), imported.card(card.id))
        assertEquals("real bytes", imported.openOriginal(attachment.id).bufferedReader().use { it.readText() })
        assertTrue(imported.messages().isEmpty())
        assertEquals(null, imported.transaction { meta("sync.phone") })
        assertFalse(File(sourceConfig, "settings-key.v1").readBytes().contentEquals(File(importedConfig, "settings-key.v1").readBytes()))
        val loaded = DesktopSettings(importedConfig, LibrarySettings(imported)).loadForEdit()
        assertEquals(desired.roleModels, loaded.roleModels)
        assertEquals(desired.assistantName, loaded.assistantName)
        assertTrue(loaded.agentDirectories.isEmpty())
        assertTrue(listOf("opencodeSessionId", "opencodeEnabled", "opencodeWriteEnabled").none(loaded.toJson()::has))
        imported.transaction { put(card.copy(document = "Edited in preview")) }
        assertEquals("Original", source.card(card.id)?.document)
        assertTrue(runCatching { DesktopPreviewProfile.main(arguments) }.isFailure)
        assertEquals("Edited in preview", imported.card(card.id)?.document)

        val home = requireNotNull(System.getenv("LOCALAPPDATA"))
        val previewRoot = File(home, "ReductionDevPreview").canonicalFile
        val snapshot = File(previewRoot, "fixture-${java.util.UUID.randomUUID()}").absoluteFile
        check(snapshot.parentFile == previewRoot && !snapshot.exists())
        try {
            DesktopPreviewProfile.main(arrayOf("--snapshot", snapshot.path, sourceData.path, sourceConfig.path))
            val sealed = DesktopSettings.openExisting(File(snapshot, "config"), File(snapshot, "data")).loadForEdit()
            assertEquals("deepseek-chat", sealed.roleModels.assistant.apis.getValue("deepseek").model)
            assertEquals("", sealed.roleModels.assistant.apis.getValue("deepseek").key)
            assertEquals("fixture-secret", device.loadForEdit().roleModels.assistant.apis.getValue("deepseek").key)
        } finally {
            check(snapshot.deleteRecursively())
        }
    }

    private fun store(directory: File) = PersonalStore(JdbcLedger(File(directory, "personal.sqlite3")))
}
