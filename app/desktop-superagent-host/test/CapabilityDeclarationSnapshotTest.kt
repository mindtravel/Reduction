package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.plugin.tool.search.WebSearchTool
import com.mindtravel.reduction.plugin.tool.search.research.WorkspaceResearchTools
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceMaterialTools
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceReadTool
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.tool.registry.LongResults
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The unified capability adapter must not change a single existing tool name or required argument.
 * This is a snapshot over the real declarations each tool module ships, not a re-implementation.
 */
class CapabilityDeclarationSnapshotTest {
    private fun tool(spec: ToolSpec) = object : ChatTool {
        override val spec = spec
        override fun execute(argumentsJson: String) = "fixture"
    }

    private fun registry() = ToolRegistry(listOf(
        tool(WorkspaceReadTool.specification),
        tool(CardTool.workspaceDeclaration(PromptPack)),
        tool(CardReadTools.searchSpec),
        tool(CardReadTools.readSpec),
        tool(WebSearchTool { emptyList() }.spec),
        tool(WorkspaceResearchTools.paperSpec),
        tool(WorkspaceResearchTools.discoverySpec),
        tool(WorkspaceMaterialTools.organizeSpec),
        tool(SubmitReplyTool().spec),
        tool(WorkspaceFileToolProvider.shellSpecification)
    ), LongResults())

    private fun parameter(param: ToolParam): String =
        listOf(param.name, param.required.toString(), param.jsonType.wire,
            param.items?.wire.orEmpty(), param.otherTypes.joinToString(",") { it.wire }).joinToString(":") +
            if (param.fields.isEmpty()) "" else "{" + param.fields.joinToString(";") { parameter(it) } + "}"

    @Test fun everyExistingDeclarationKeepsItsParameterNamesRequirednessAndTypes() {
        val canonical = registry().specs().joinToString("\n") { spec ->
            spec.name + "(" + spec.parameters.joinToString(";") { parameter(it) } + ")"
        }
        // Captured from the declarations before the capability table was removed.
        assertEquals("d3b8d3c92ea40181526fb778846d6846fdb892c0a8b92c9951637f6b08deb213",
            ModelText.sha256(canonical))
    }

    @Test fun everyExistingDeclarationKeepsItsNameAndRequiredArguments() {
        val registry = registry()

        val expected = linkedMapOf(
            "read" to emptyList<String>(),
            "card" to listOf("summary"),
            "search_cards" to listOf("query"),
            "read_card" to listOf("card_ref"),
            "web_search" to listOf("summary", "query"),
            "arxiv_pdf" to listOf("summary", "id"),
            "alphaxiv_discover" to listOf("summary"),
            "organize_cards" to listOf("summary"),
            "submit_reply" to listOf("summary", "spoken"),
            "shell" to emptyList(),
            "read_more" to listOf("summary")
        )
        val actual = registry.specs().associate { spec ->
            spec.name to spec.parameters.filter { it.required }.map { it.name }
        }
        assertEquals(expected, actual)
        assertEquals(expected.keys.toList(), registry.specs().map { it.name })
    }
}
