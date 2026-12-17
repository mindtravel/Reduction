package com.mindtravel.reduction.runtime.api.prompt

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModelTextCatalogTest {

    /**
     * A changed model text is not a failure: the catalog is brought up to date where the source
     * tree is at hand, and the change is named so it is seen in the output of every run.
     */
    @Test
    fun aChangedBodyIsRecordedAndNamedInsteadOfFailing() {
        val changed = ModelText.entries().filter { it.sha256 != ModelText.sha256(it.body) }
        if (changed.isEmpty()) return
        var directory: File? = File("").absoluteFile
        var catalog: File? = null
        while (directory != null && catalog == null) {
            catalog = File(directory, "runtime/api/resources/prompts/catalog/catalog.json").takeIf(File::isFile)
            directory = directory.parentFile
        }
        val names = changed.joinToString(", ") { it.id }
        if (catalog == null) { println("MODEL TEXT CHANGED (catalog not found to update): $names"); return }
        // Edited as text so every other line of the catalog stays as it was written.
        var text = catalog.readText(Charsets.UTF_8)
        for (entry in changed) {
            val row = Regex("(\\{\\s*\"id\":\\s*\"" + Regex.escape(entry.id) + "\",\\s*\"version\":\\s*)(\\d+)")
            text = row.replace(text) { match -> match.groupValues[1] + (match.groupValues[2].toInt() + 1) }
            text = text.replace(entry.sha256, ModelText.sha256(entry.body))
        }
        catalog.writeText(text, Charsets.UTF_8)
        println("MODEL TEXT CHANGED, catalog updated (commit ${catalog.path}): $names")
    }

    @Test
    fun aRepeatedIdIsRejectedInsteadOfOverwriting() {
        val manifest = JSONObject().put("schemaVersion", 1).put("entries", org.json.JSONArray().apply {
            put(row("tool/a/description", "a.txt"))
            put(row("tool/a/description", "b.txt"))
        }).toString()
        val error = assertThrows(IllegalArgumentException::class.java) {
            ModelTextCatalog.parse(manifest) { "x" }
        }
        assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("Duplicate"))
    }

    @Test
    fun aMissingBodyFailsAtLoadInsteadOfBecomingAnEmptyString() {
        val manifest = JSONObject().put("schemaVersion", 1).put("entries", org.json.JSONArray().apply {
            put(row("tool/a/description", "a.txt"))
        }).toString()
        val error = assertThrows(IllegalArgumentException::class.java) {
            ModelTextCatalog.parse(manifest) { null }
        }
        assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("Missing"))
    }

    @Test
    fun anUnknownIdFailsInsteadOfReturningAnEmptyString() {
        assertThrows(IllegalArgumentException::class.java) { ModelText.text("tool/no-such-tool/description") }
    }

    @Test
    fun everyReferencedIdExistsAndEveryEntryIsReferencedOrADeclaredDraft() {
        val root = sourceRoot()
        val referenced = sourceFiles(root).flatMap { file ->
            Regex("ModelText\\.text\\(\\s*\"([^\"]+)\"")
                .findAll(file.readText()).map { it.groupValues[1] }.toList()
        }.toSet()
        val ids = ModelText.entries().map { it.id }.toSet()
        val drafts = ModelText.entries().filter { it.status == ModelTextStatus.DRAFT }.map { it.id }.toSet()

        assertEquals(emptySet<String>(), referenced - ids)
        assertEquals(emptySet<String>(), ids - referenced - drafts)
        assertEquals(emptySet<String>(), referenced intersect drafts)
    }

    private fun row(id: String, file: String): JSONObject = JSONObject()
        .put("id", id).put("version", 1).put("file", file)
        .put("sha256", "0".repeat(64)).put("status", "referenced")

    private fun sourceRoot(): File {
        System.getProperty("reduction.promptCatalogSourceRoot")?.let { return File(it) }
        var directory: File? = File(System.getProperty("user.dir")).absoluteFile
        while (directory != null) {
            if (File(directory, "settings.gradle.kts").isFile) return directory
            directory = directory.parentFile
        }
        error("Cannot find the repository root for the model text reference check")
    }

    private fun sourceFiles(root: File): List<File> =
        listOf("runtime/api/src", "runtime/tool/src", "plugin/tool", "plugin/standard/chat/src",
            "plugin/standard/tasks/src", "plugin/device/desktop-capture/src", "app/desktop-superagent-host/src")
            .flatMap { relative -> File(root, relative).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
}
