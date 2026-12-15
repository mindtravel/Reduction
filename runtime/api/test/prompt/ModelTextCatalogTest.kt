package com.mindtravel.reduction.runtime.api.prompt

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModelTextCatalogTest {

    @Test
    fun everyBodyStillMatchesTheBytesMovedIntoTheCatalog() {
        for (entry in ModelText.entries()) {
            assertEquals("model text changed since it was moved: ${entry.id}",
                entry.sha256, ModelText.sha256(entry.body))
        }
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
        assertEquals(setOf("harness/superagent-beta/tool/refusal/job_wait",
            "harness/superagent-beta/tool/refusal/timeout", "tool/workspace_summary/too_long"), ids - referenced - drafts)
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
        listOf("runtime/tool/src", "plugin/tool", "plugin/standard/chat/src",
            "plugin/standard/tasks/src", "plugin/device/desktop-capture/src", "app/desktop-superagent-host/src")
            .flatMap { relative -> File(root, relative).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
}
