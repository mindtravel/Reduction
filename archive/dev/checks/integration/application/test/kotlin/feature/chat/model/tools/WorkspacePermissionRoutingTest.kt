package com.mindtravel.reduction.checks.application.feature.chat.model.tools

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.DelegateTaskTool
import com.mindtravel.reduction.plugin.standard.chat.tools.AssistantTools

import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspacePermissionRoutingTest {
    @get:Rule val temporary = TemporaryFolder()
    private val policyField = WorkflowPolicy::class.java.getDeclaredField("installed").apply { isAccessible = true }
    private var previousPolicy: Any? = null
    private val exactName = "实验室/报销/硬盘报销核对"
    private val projects = listOf("实验室", "personal", "停用卡片", "未授权")
    private val submissions = mutableListOf<JSONObject>()

    @Before fun preservePolicy() { previousPolicy = policyField.get(null) }
    @After fun restorePolicy() { policyField.set(null, previousPolicy) }

    private fun configure(cardEnabled: Boolean = true): File {
        val config = temporary.newFolder()
        val workflow = File(config, "workflow").apply { mkdirs() }
        val tools = JSONObject().apply { WorkflowRole.entries.forEach { role ->
            put(role.id, JSONArray(role.supported.filter { cardEnabled || role != WorkflowRole.PERSONAL || it != "card" }.sorted()))
        } }
        fun grant() = JSONObject().put("profile", "personal").put("usePersonalCards", true)
            .put("card", JSONArray(listOf("read", "deliver", "edit")))
        File(workflow, "tools.json").writeText(tools.toString())
        File(workflow, "workspaces.json").writeText(JSONObject()
            .put("实验室", grant().put("cardNames", JSONArray(listOf(exactName))))
            .put("personal", grant())
            .put("停用卡片", grant().put("denyTools", JSONArray(listOf("card"))))
            .toString())
        WorkflowPolicy.useConfig(config)
        return config
    }

    private fun delegate(): DelegateTaskTool = requireNotNull(DelegateTaskTool.create(
        AppSettings(agentDirectories = projects.mapIndexed { index, name -> AgentDirectory("fixture/$index", false, projectId = name) }),
        "permission-routing", "根据已交付汇报保存报销核对卡",
        submit = { submissions += JSONObject(it.toString()); JSONObject().put("id", "11111111-1111-4111-8111-111111111111") },
        receipt = { _, ticket -> JSONObject().put("ticket", ticket).put("status", "queued") },
        report = { _, _ -> JSONObject().put("revision", "pinned") },
        selectedCardId = { error("No personal card data should be read") }))

    private fun modelParameters(tool: ChatTool): JSONObject {
        val registry = ToolRegistry(AssistantTools(tool, { null }, { false }).tools())
        var received: JSONObject? = null
        val gateway = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                received = request.tools.single { it.name == "send_request" }.toJson()
                    .getJSONObject("function").getJSONObject("parameters").getJSONObject("properties")
                onEvent(ChatStreamEvent.Content("已核对权限"))
                onEvent(ChatStreamEvent.Finished("stop"))
                onEvent(ChatStreamEvent.Done)
            }
        }
        ChatSession(gateway, pause = {}).run(
            ChatRequest("fixture", "model", listOf(ChatMessage(Role.USER, "核对报销")), emptyList()), registry,
            object : ChatCallbacks {
                override fun onToken(text: String) {}
                override fun onToolStarted(name: String, summary: String, arguments: String, announce: Boolean) {}
                override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String) {}
                override fun onRetrying(attempt: Int, attempts: Int) {}
                override fun onCompleted(fullText: String) {}
                override fun onFailed(message: String) { fail(message) }
            })
        return requireNotNull(received)
    }

    private fun describedGrants(parameters: JSONObject): JSONObject =
        JSONObject(parameters.getJSONObject("workspace").getString("description").substringAfterLast('\n'))

    @Test fun actualModelRequestContainsWorkspaceActionsExactNamesAndLibraryScope() {
        configure()
        val tool = delegate()
        // The public facade must work from a declared spec alone, as it does with the phone's remote tool.
        val remote = object : ChatTool {
            override val spec = tool.spec
            override fun execute(argumentsJson: String) = tool.execute(argumentsJson)
        }
        val parameters = modelParameters(remote)
        val description = parameters.getJSONObject("workspace").getString("description")
        assertTrue(description.contains(tool.spec.parameters.single { it.name == "project" }.description))
        assertTrue(description.contains("完整卡名精确匹配"))
        assertTrue(parameters.getJSONObject("use_reply").getString("description").contains("具备目标卡交付权限"))
        val grants = describedGrants(parameters)
        val lab = grants.getJSONObject("实验室")
        assertEquals(listOf(exactName), lab.getJSONArray("cardNames").toList())
        assertEquals(setOf("read", "deliver"), lab.getJSONArray("card").toList().toSet())
        assertTrue(lab.getBoolean("usePersonalCards"))
        assertEquals("personal", lab.getString("library"))
        assertTrue(grants.getJSONObject("personal").isNull("cardNames"))
        assertEquals(setOf("read", "edit", "deliver"), grants.getJSONObject("personal").getJSONArray("card").toList().toSet())
        assertEquals(0, grants.getJSONObject("停用卡片").getJSONArray("card").length())
        assertEquals(0, grants.getJSONObject("未授权").getJSONArray("card").length())
        assertEquals("workspace", grants.getJSONObject("未授权").getString("library"))

        ToolRegistry(AssistantTools(remote, { null }, { false }).tools()).execute("send_request",
            """{"workspace":"personal","message":"根据汇报制卡","use_reply":"实验室/source/pinned/0"}""")
        val sent = submissions.single()
        assertEquals("personal", sent.getString("project"))
        val source = sent.getJSONArray("sourceReports").getJSONObject(0)
        assertEquals("实验室", source.getString("project"))
        assertEquals("source", source.getString("ticket"))
        assertEquals("pinned", source.getString("revision"))
    }

    @Test fun modelDeclarationUsesLiveCardDenialAndGlobalCardSwitch() {
        val config = configure()
        val file = File(config, "workflow/workspaces.json")
        val changed = JSONObject(file.readText())
        changed.getJSONObject("实验室").put("denyTools", JSONArray(listOf("card")))
        file.writeText(changed.toString())
        assertEquals(0, describedGrants(modelParameters(delegate())).getJSONObject("实验室").getJSONArray("card").length())

        configure(cardEnabled = false)
        val grants = describedGrants(modelParameters(delegate()))
        for (project in projects) assertEquals(project, 0, grants.getJSONObject(project).getJSONArray("card").length())
        assertEquals(listOf(exactName), grants.getJSONObject("实验室").getJSONArray("cardNames").toList())
        assertTrue(grants.getJSONObject("实验室").getBoolean("usePersonalCards"))
        assertTrue(WorkflowPolicy.cardGrant("实验室").card.isEmpty())
    }
}
