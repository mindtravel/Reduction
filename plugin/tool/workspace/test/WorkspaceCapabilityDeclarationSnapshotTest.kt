package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

/** Wrapping the workspace tools as capabilities must not change their names or required arguments. */
class WorkspaceCapabilityDeclarationSnapshotTest {
    private fun tool(spec: ToolSpec) = object : ChatTool {
        override val spec = spec
        override fun execute(argumentsJson: String) = "fixture"
    }

    @Test fun workspaceDeclarationsKeepTheirNamesAndRequiredArguments() {
        val registry = ToolRegistry(listOf(
            tool(WorkspaceBash.specification),
            tool(WorkspaceReadTool.specification),
            tool(WorkspaceMaterialTools.organizeSpec)
        ))
        val expected = linkedMapOf(
            "shell" to emptyList<String>(),
            "read" to emptyList(),
            "organize_cards" to listOf("summary")
        )
        assertEquals(expected, registry.specs().associate { spec ->
            spec.name to spec.parameters.filter { it.required }.map { it.name }
        })
    }
}
