package com.mindtravel.reduction.runtime.api.io

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class UserFileTest {
    @get:Rule val temporary = TemporaryFolder()

    private data class Note(val title: String, val lines: List<String>)

    private val reports = mutableListOf<String>()

    private val previous = """
        {"schema":1,"title":"old","legacy":["a","b"]}
    """.trimIndent()

    private val current = """
        {"schema":2,"title":"old","lines":["a","b"]}
    """.trimIndent()

    private fun declaration(
        policy: SavePolicy = SavePolicy.Refuse,
        install: (File, File) -> Unit = { from, target -> target.installFrom(from) },
        legacyDocument: ((String) -> JSONObject?)? = null
    ) = UserFile(
        name = "notes.json",
        writes = 2,
        reads = 1..2,
        default = { Note("default", emptyList()) },
        parse = { json ->
            val lines = json.getJSONArray("lines")
            Note(json.getString("title"), (0 until lines.length()).map(lines::getString))
        },
        render = { note -> JSONObject().put("title", note.title).put("lines", JSONArray(note.lines)) },
        migrations = mapOf(1 to { json ->
            json.put("lines", json.remove("legacy") ?: JSONArray())
            json
        }),
        legacyDocument = legacyDocument,
        onUnreadableSave = policy,
        report = { reports += it },
        install = install
    )

    private fun file(name: String = "notes.json") = File(temporary.root, name)

    private fun json(file: File) = JSONObject(file.readText())

    @Test fun UF01_aFirstSaveWritesTheCurrentSchema() {
        val target = file()

        declaration().save(target, Note("first", listOf("a", "b")))

        assertEquals(2, json(target).getInt("schema"))
        assertEquals(Note("first", listOf("a", "b")), declaration().read(target))
        assertTrue(reports.toString(), reports.isEmpty())
    }

    @Test fun UF02_anOldVersionIsUpgradedInMemoryAndTheFileDoesNotChange() {
        val target = file().apply { writeText(previous) }
        val before = target.readBytes()

        assertEquals(Note("old", listOf("a", "b")), declaration().read(target))
        assertArrayEquals(before, target.readBytes())
        assertTrue(reports.toString(), reports.isEmpty())
    }

    @Test fun legacyDocumentTurnsANonObjectDocumentIntoVersionOneForReading() {
        val target = file().apply { writeText("""["a","b"]""") }
        val before = target.readBytes()
        val declaration = declaration(legacyDocument = { text ->
            JSONObject().put("title", "old").put("legacy", JSONArray(text))
        })

        assertEquals(Note("old", listOf("a", "b")), declaration.read(target))
        assertArrayEquals(before, target.readBytes())
        assertTrue(reports.toString(), reports.isEmpty())
    }

    @Test fun legacyDocumentAlsoAppliesWhenTheNextSaveIsEncoded() {
        val target = file().apply { writeText("""["a","b"]""") }

        declaration(legacyDocument = { text ->
            JSONObject().put("title", "old").put("legacy", JSONArray(text))
        }).save(target, Note("new", listOf("x")))

        val saved = json(target)
        assertEquals(2, saved.getInt("schema"))
        assertEquals("new", saved.getString("title"))
        assertEquals("x", saved.getJSONArray("lines").getString(0))
        assertEquals(Note("new", listOf("x")), declaration().read(target))
    }

    @Test fun aLegacyHookThatReturnsNullLeavesTheFileUnusable() {
        val target = file().apply { writeText("{ not json") }
        val before = target.readBytes()

        assertEquals(Note("default", emptyList()),
            declaration(legacyDocument = { null }).read(target))
        assertArrayEquals(before, target.readBytes())
        assertTrue(reports.single().contains("不是合法 JSON"))
    }

    @Test fun UF03_aSaveWritesTheCurrentSchemaAndKeepsUnknownTopLevelKeys() {
        val target = file().apply {
            writeText("""{"schema":1,"title":"old","legacy":["a"],"future":{"keep":true},"number":7}""")
        }

        declaration().save(target, Note("new", listOf("x")))

        val saved = json(target)
        assertEquals(2, saved.getInt("schema"))
        assertEquals("new", saved.getString("title"))
        assertEquals("x", saved.getJSONArray("lines").getString(0))
        assertTrue(saved.getJSONObject("future").getBoolean("keep"))
        assertEquals(7, saved.getInt("number"))
        assertFalse(saved.has("legacy"))
    }

    @Test fun UF04_aSaveReadsBackAsTheSameValue() {
        val target = file()

        declaration().save(target, Note("roundtrip", listOf("1", "2")))

        assertEquals(Note("roundtrip", listOf("1", "2")), declaration().read(target))
    }

    @Test fun UF04_anInterruptedSaveLeavesThePreviousFileIntact() {
        val target = file().apply { writeText(current) }
        val before = target.readBytes()

        val failure = assertThrows(IOException::class.java) {
            declaration(install = { _, _ -> throw IOException("injected before move") })
                .save(target, Note("new", listOf("x")))
        }
        assertEquals("injected before move", failure.message)
        assertArrayEquals(before, target.readBytes())
    }

    @Test fun UF05_invalidEmptyOversizeAndNewerSchemasAreUnusable() {
        val cases = listOf(
            "{ not json",
            "",
            "{\"schema\":3,\"title\":\"future\",\"lines\":[]}",
            "{\"schema\":2,\"title\":\"" + "x".repeat(UserFile.DEFAULT_MAX_BYTES) + "\"}"
        )
        for ((index, text) in cases.withIndex()) {
            val target = file("unusable-$index.json").apply { writeText(text) }
            val inspection = declaration().inspect(target)
            assertTrue("case $index: $inspection", inspection is UserFileInspection.Unusable)
        }
    }

    @Test fun UF06_anUnusableFileReadsAsTheDefaultAndReports() {
        val target = file().apply { writeText("{ not json") }
        val before = target.readBytes()

        assertEquals(Note("default", emptyList()), declaration().read(target))
        assertArrayEquals(before, target.readBytes())
        val message = reports.single()
        assertTrue(message, message.contains("notes.json"))
        assertTrue(message, message.contains("已使用内置默认值"))
        assertFalse(message, message.contains("{ not json"))
    }

    @Test fun UF06_aParseOrMigrationFailureReadsAsTheDefault() {
        val target = file().apply { writeText("""{"schema":2,"title":"no lines"}""") }

        assertEquals(Note("default", emptyList()), declaration().read(target))
        assertTrue(reports.single().contains("内容格式无效"))
    }

    @Test fun UF07_aRefusedSaveNamesTheFileAndChangesNothing() {
        val target = file().apply { writeText("""{"schema":3,"title":"future","lines":[]}""") }
        val before = target.readBytes()

        val failure = assertThrows(UserFileUnreadable::class.java) {
            declaration().save(target, Note("new", listOf("x")))
        }
        assertEquals(target, failure.path)
        assertArrayEquals(before, target.readBytes())
    }

    @Test fun UF07_aSchemaAboveTheReadableRangeIsNeverOverwrittenUnderRefuse() {
        val target = file().apply { writeText("""{"schema":99,"title":"future","lines":[]}""") }
        val before = target.readBytes()

        assertThrows(UserFileUnreadable::class.java) { declaration().save(target, Note("new", emptyList())) }
        assertArrayEquals(before, target.readBytes())
    }

    @Test fun UF08_backupThenOverwriteKeepsTheOldFileUnderATimestampedName() {
        val target = file().apply { writeText("{ not json") }
        val before = target.readBytes()

        declaration(SavePolicy.BackupThenOverwrite).save(target, Note("new", listOf("x")))

        val backups = temporary.root.listFiles().orEmpty().filter { it.name.startsWith("notes.json.unreadable-") }
        assertEquals(1, backups.size)
        assertArrayEquals(before, backups.single().readBytes())
        assertEquals(2, json(target).getInt("schema"))
        assertEquals(Note("new", listOf("x")), declaration().read(target))
    }

    @Test fun everyReadLeavesTheBytesOnDiskAndTheDirectoryUntouched() {
        val targets = listOf(previous, current, "{ not json", "{\"schema\":99,\"lines\":[]}").mapIndexed { index, text ->
            file("read-$index.json").apply { writeText(text) }
        }
        for (target in targets) {
            val before = target.readBytes()
            declaration().read(target)
            assertArrayEquals(target.name, before, target.readBytes())
        }
        val entries = temporary.root.listFiles().orEmpty().map { it.name }.toSet()

        val missing = file("missing.json")
        declaration().read(missing)

        assertFalse(missing.exists())
        assertEquals(entries, temporary.root.listFiles().orEmpty().map { it.name }.toSet())
    }

    @Test fun entryLevelReadingSkipsBadRowsAndSavingPreservesThem() {
        val target = file("entries.json").apply {
            writeText("""{"good":"a","bad":7,"object":{"nested":true}}""")
        }
        val declaration = EntryFile<String>(
            name = "entries.json",
            writes = 1,
            reads = 1..1,
            parse = { _, value -> value as? String ?: throw IllegalArgumentException("not text") },
            render = { it },
            onUnreadableSave = SavePolicy.Refuse,
            report = { reports += it }
        )

        assertEquals(mapOf("good" to "a"), declaration.readEntries(target))
        assertEquals(2, reports.size)

        declaration.saveEntry(target, "good", "b")

        val saved = json(target)
        assertEquals("b", saved.getString("good"))
        assertEquals(7, saved.getInt("bad"))
        assertTrue(saved.getJSONObject("object").getBoolean("nested"))
        assertFalse(saved.has("schema"))
    }

    @Test fun versionOneKeepsTheShapeEarlierReleasesWroteSoTheyCanStillReadIt() {
        val target = file("plain.json")
        val plain = UserFile<JSONObject>(name = "plain.json", writes = 1, reads = 1..1,
            default = { JSONObject() }, parse = { it }, render = { it })

        plain.save(target, JSONObject().put("a", 1))

        assertEquals(setOf("a"), json(target).keySet())
        assertEquals(1, plain.read(target).getInt("a"))
    }

    @Test fun aSaveRemovesWhatTheCallerRemovedAndKeepsWhatTheDeclarationDoesNotUnderstand() {
        val target = file("plain.json").apply { writeText("""{"keep":1,"drop":2}""") }
        val plain = UserFile<JSONObject>(name = "plain.json", writes = 1, reads = 1..1,
            default = { JSONObject() }, parse = { it }, render = { it })

        plain.save(target, plain.read(target).also { it.remove("drop") })

        assertEquals(setOf("keep"), json(target).keySet())

        val entries = EntryFile<String>(name = "entries.json", writes = 1, reads = 1..1,
            parse = { _, value -> value as? String ?: throw IllegalArgumentException("not text") },
            render = { it }, report = { reports += it })
        val file = file("entries.json").apply { writeText("""{"a":"x","b":"y","unreadable":7}""") }

        entries.save(file, entries.readEntries(file) - "b")

        assertEquals(setOf("a", "unreadable"), json(file).keySet())
    }

    @Test fun aVersionOneDocumentThatIsNotAnObjectIsWrittenBackInItsOwnShape() {
        val target = file("list.json").apply { writeText("""["b","a"]""") }
        val list = UserFile<List<String>>(name = "list.json", writes = 1, reads = 1..1,
            default = { emptyList() },
            parse = { json -> json.getJSONArray("items").let { items -> (0 until items.length()).map(items::getString) } },
            render = { JSONObject().put("items", JSONArray(it)) },
            legacyDocument = { text -> JSONObject().put("items", JSONArray(text)) },
            legacyText = { it.getJSONArray("items").toString() })

        assertEquals(listOf("b", "a"), list.read(target))
        list.save(target, listOf("c"))

        assertEquals("""["c"]""", target.readText())
        assertEquals(listOf("c"), list.read(target))
    }
}
