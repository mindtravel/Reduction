package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.CardEffect
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.TestWorkspaceToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardAccess
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSourceMounts
import com.mindtravel.reduction.runtime.platform.PlatformPaths
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The model-facing CARD declaration must be projected through the live workspace grant. */
class CardDeclarationAuthorizationTest {
    private val editingFields = CardAction.entries
        .filter { it.effect == CardEffect.EDIT }
        .flatMap { it.modelArguments() }.toSet() -
        CardAction.entries.filter { it.effect == CardEffect.READ }.flatMap { it.modelArguments() }.toSet() - "action"

    /** Only card registration is exercised here; the rest of the workspace catalogue is out of scope. */
    private class FakeWorkspaceToolCatalog : TestWorkspaceToolCatalog() {
        private val registered = mutableListOf<ChatTool>()

        override fun registerCard(
            tool: ChatTool,
            policy: WorkspaceCardAccess,
            describe: (JSONObject) -> WorkspaceToolEffect,
            authorizeCard: (JSONObject) -> Unit
        ) {
            registered += object : ChatTool by tool {
                override val spec: ToolSpec get() = policy.declaration(tool.spec)
            }
        }

        override val tools: List<ChatTool> get() = registered
    }

    private class Fixture(private val project: String = "personal", grant: () -> WorkspaceGrant) : AutoCloseable {
        private val root = Files.createTempDirectory("card-declaration-").toFile()
        private val settings = object : WorkspaceDirectoryGrants {
            override val agentDirectories = listOf(AgentDirectory(root.path, WorkspacePermission.WRITE, projectId = project))
        }
        private val mounts = object : WorkspaceSourceMounts {
            override fun folderNames() = emptyList<String>()
            override fun resolve(folder: String, relative: String, settings: WorkspaceDirectoryGrants) = File(root, relative)
        }
        private val policy = WorkspaceCardPolicy(PlatformPaths { File(it) }, project, root, { settings }, mounts, emptyList(), grant)
        val catalog = FakeWorkspaceToolCatalog()
        private val prompts = object : PromptCatalog {
            override fun resource(id: String) = PromptResource.text(id, "")
            override fun assistant(supplement: PromptResource?, canDelegate: Boolean) = emptyList<PromptResource>()
            override fun render(parts: List<PromptResource>, separator: String, body: (PromptResource) -> String) =
                parts.joinToString(separator, transform = body)
        }

        init {
            val tool = object : ChatTool {
                override val spec: ToolSpec = CardTool.workspaceDeclaration(prompts)
                override fun execute(argumentsJson: String) = ""
            }
            catalog.registerCard(tool, policy)
        }

        fun operationProperties(): JSONObject = catalog.tools.single().spec.toJson()
            .getJSONObject("function").getJSONObject("parameters")
            .getJSONObject("properties").getJSONObject("do").getJSONObject("properties")

        override fun close() { root.deleteRecursively() }
    }

    @Test fun readOnlyGrantHidesWriteOperationsAndPrivateFields() {
        Fixture { WorkspaceGrant(personal = true, card = setOf("read")) }.use { fixture ->
            val fields = fixture.operationProperties()
            assertTrue(
                "只读声明仍暴露写操作字段：${fields.keySet().intersect(editingFields)}",
                fields.keySet().intersect(editingFields).isEmpty()
            )
            assertTrue(
                "只读声明的 action 仍含写操作：${fields.getJSONObject("action").getJSONArray("enum")}",
                fields.getJSONObject("action").getJSONArray("enum").toString() == """["table.range.describe","table.reconcile"]"""
            )
        }
    }

    @Test fun declarationPlacesSourceInsideDoAndShowsBothShortestReadForms() {
        Fixture { WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver")) }.use { fixture ->
            val function = fixture.catalog.tools.single().spec.toJson().getJSONObject("function")
            val properties = function.getJSONObject("parameters").getJSONObject("properties")
            assertTrue("source 不能作为顶层字段声明", !properties.has("source"))
            val operation = properties.getJSONObject("do")
            val fields = operation.getJSONObject("properties")
            assertTrue("source 应在 do 内声明", fields.has("source"))
            val doDescription = operation.getString("description")
            assertTrue(doDescription, """{"card":"卡名"}""" in doDescription)
            assertTrue(doDescription, """{"card":"卡名","do":{"source":true}}""" in doDescription)
            val sourceDescription = fields.getJSONObject("source").getString("description")
            assertTrue(sourceDescription, """{"card":"卡名","do":{"source":true}}""" in sourceDescription)
            assertTrue("不能再用单独传 true 引导顶层写法：$sourceDescription", "单独传 true" !in sourceDescription)
        }
    }

    @Test fun readOnlyGrantUsesTheInDoSourceExample() {
        Fixture { WorkspaceGrant(personal = true, card = setOf("read")) }.use { fixture ->
            val source = fixture.operationProperties().getJSONObject("source").getString("description")
            assertTrue(source, """{"card":"卡名","do":{"source":true}}""" in source)
        }
    }

    @Test fun readWriteGrantExposesWriteOperationsAndPrivateFields() {
        Fixture {
            WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver"))
        }.use { fixture ->
            val fields = fixture.operationProperties()
            assertTrue("读写声明缺少 private 字段", "private" in fields.keySet())
            assertTrue("读写声明缺少 components 字段", "components" in fields.keySet())
            assertTrue(
                "读写声明的 action 缺少表格写操作",
                fields.getJSONObject("action").getJSONArray("enum").toString().contains("table.cell.replace")
            )
        }
    }

    /** Each role reads what cards are on the tools it has, in the words meant for it. */
    @Test fun everyRoleSeesWhatCardsAre() {
        val writing = "卡片是用户的记忆。做完一件事，把做了什么、结论、成果在哪写成一张卡；用户要用卡片交付时，成果本身也写在卡里。"
        val memory = "卡片是你和用户共同的记忆：用户说过的事、做过的工作和结论都记在这里。回答前先查。"
        assertEquals(writing, CardReadTools.CARD_WRITING)
        assertEquals(memory, CardReadTools.CARD_MEMORY)
        fun assertSays(fact: String, description: String) =
            assertTrue("工具声明缺少：$fact\n$description", description.contains(fact))
        Fixture { WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver")) }.use {
            assertSays(writing, it.catalog.tools.single().spec.description)
        }
        Fixture(project = "research") { WorkspaceGrant(card = setOf("read")) }.use {
            assertSays(writing, it.catalog.tools.single().spec.description)
        }
        val assistant = CardReadTools({ error("assistant declarations do not open the library") }).tools()
        assistant.forEach { assertSays(memory, it.spec.description) }
    }
}
