package com.mindtravel.reduction.data.sync

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppearancePreferencesTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun target() = File(temporary.root, "appearance.json")

    @Test fun absentFileReadsAsEmptyAndTheFirstSaveWritesTheCurrentSchema() {
        val file = target()
        val preferences = AppearancePreferences(file) { 100L }

        assertEquals(0, preferences.export().length())
        assertTrue(preferences.set("language", "zh"))

        val saved = JSONObject(file.readText())
        assertEquals(1, saved.getInt("schema"))
        assertEquals("zh", saved.getJSONObject("language").getString("value"))
        assertEquals(100L, saved.getJSONObject("language").getLong("at"))
        assertFalse(preferences.export().has("schema"))
        assertEquals("zh", preferences.export().getJSONObject("language").getString("value"))
    }

    @Test fun emptyFileReadsAsEmptyAndIsLeftUntouched() {
        val file = target().apply { writeText("") }
        val before = file.readBytes()

        assertEquals(0, AppearancePreferences(file).export().length())
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun invalidJsonReadsAsEmptyAndIsLeftUntouched() {
        val file = target().apply { writeText("{ not json") }
        val before = file.readBytes()

        assertEquals(0, AppearancePreferences(file).export().length())
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun oneBadEntryIsSkippedAndTheOtherSurvives() {
        val file = target().apply {
            writeText("""{"schema":1,"language":{"value":"zh","at":3},"skin":{"value":"!!!","at":4}}""")
        }
        val before = file.readBytes()
        val preferences = AppearancePreferences(file)

        val exported = preferences.export()
        assertEquals(setOf("language"), exported.keySet())
        assertEquals("zh", exported.getJSONObject("language").getString("value"))
        assertFalse(exported.has("schema"))
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun savingOtherEntriesKeepsTheEntryThatCouldNotBeRead() {
        val file = target().apply {
            writeText("""{"language":{"value":"zh","at":3},"skin":{"value":"!!!","at":4}}""")
        }
        val preferences = AppearancePreferences(file) { 100L }

        assertTrue(preferences.set("language", "en"))

        val saved = JSONObject(file.readText())
        assertEquals("en", saved.getJSONObject("language").getString("value"))
        assertEquals("!!!", saved.getJSONObject("skin").getString("value"))
        assertEquals(4L, saved.getJSONObject("skin").getLong("at"))
    }

    @Test fun savingOverAnUnusableFileKeepsTheOriginalBytesInABackup() {
        val file = target().apply { writeText("{ not json") }
        val before = file.readBytes()

        assertTrue(AppearancePreferences(file) { 100L }.set("language", "zh"))

        val backups = temporary.root.listFiles().orEmpty()
            .filter { it.name.startsWith("appearance.json.unreadable-") }
        assertEquals(1, backups.size)
        assertArrayEquals(before, backups.single().readBytes())
        assertEquals(1, JSONObject(file.readText()).getInt("schema"))
    }

    @Test fun mergeKeepsTheNewerEntryAndTheTieBreakConverges() {
        var changes = 0
        val file = target().apply { writeText("""{"language":{"value":"zh","at":5}}""") }
        val preferences = AppearancePreferences(file) { 100L }.also { it.onChange = { changes++ } }

        assertTrue(preferences.merge(JSONObject()
            .put("language", JSONObject().put("value", "en").put("at", 6))
            .put("skin", JSONObject().put("value", "ink").put("at", 4))))
        assertEquals("en", preferences.export().getJSONObject("language").getString("value"))
        assertEquals("ink", preferences.export().getJSONObject("skin").getString("value"))

        assertFalse(preferences.merge(JSONObject()
            .put("language", JSONObject().put("value", "en").put("at", 6))))
        assertEquals("en", preferences.export().getJSONObject("language").getString("value"))
        assertEquals(1, changes)
    }

    @Test fun seedDoesNotReplaceAnEntryThatIsAlreadyPresent() {
        val file = target().apply { writeText("""{"skin":{"value":"ink","at":9}}""") }
        val preferences = AppearancePreferences(file) { 100L }

        assertFalse(preferences.set("skin", "paper", seed = true))
        assertEquals("ink", preferences.export().getJSONObject("skin").getString("value"))
    }
}
