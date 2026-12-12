package com.mindtravel.reduction.plugin.skill.harness.prompts

import com.mindtravel.reduction.plugin.skill.PromptPack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WorkflowResourcesTest {
    private fun read(path: String): String =
        assertNotNull(javaClass.getResourceAsStream("/$path"), "Missing runtime resource $path")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }

    @Test
    fun workflowDefaultsStayAtTheirRuntimePaths() {
        val defaults = PromptPack.definitions.filter { it.configPath != null }
        assertTrue(defaults.isNotEmpty())
        for (resource in defaults) {
            val path = assertNotNull(resource.configPath)
            assertEquals(resource.source, read(path), path)
        }
        assertTrue(read("workflow/tools.json").isNotBlank())
        assertTrue(read("workflow/workspaces.json").isNotBlank())
    }
}
