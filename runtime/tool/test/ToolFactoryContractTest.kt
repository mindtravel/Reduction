package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolAuthority
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.platform.PlatformProcesses
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import java.io.File
import java.io.IOException
import java.nio.file.NoSuchFileException
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolFactoryContractTest {
    private val platform = object : PlatformProcesses {
        override fun localPath(path: String) = File(path)
    }
    private val authority = object : WorkspaceToolAuthority {
        override fun requireEnabled(name: String) {}
        override fun authorize(name: String, arguments: JSONObject) {}
        override fun effect(name: String, arguments: JSONObject) = WorkspaceToolEffect.REPEATABLE
        override fun origins() = JSONObject()
    }
    private fun binding(record: (ToolInvocation, ToolResult) -> Unit): ToolBinding {
        val root = File("fixture").absoluteFile
        return ToolBinding(
            project = "example", workspace = WorkspaceAccess(root.path, WorkspacePermission.READ, emptyList()),
            executionDirectory = File(root, "work"), stateDirectory = File(root, "state"),
            materials = ToolMaterials(File(root, "objects"), JSONObject()), signal = CancelSignal(),
            grants = { WorkspaceGrant() }, checkActive = {}, authorize = { _, _ -> },
            nestedExecutionId = { owner, n -> "${owner.executionId}-$n" },
            operationId = { owner, _ -> owner.executionId },
            freezeCard = { id, card -> ToolCardSnapshot(id, card.title, card.hash, "frozen-revision") },
            recordOutcome = record
        )
    }

    /**
     * L27: a tool that rejects its arguments while they are being authorized answers the model with a
     * failed result it can act on. The turn must not end, and the tool must not run.
     */
    @Test fun argumentsRejectedDuringAuthorizationComeBackAsAFailedResultTheModelCanCorrect() {
        val observed = mutableListOf<ToolResult>()
        var executions = 0
        val correction = "字段 create 属于 do。示例：{\"card\":\"卡名\",\"do\":{\"note\":\"单行原文\"}}"
        val rejecting = object : WorkspaceToolAuthority {
            override fun requireEnabled(name: String) {}
            override fun authorize(name: String, arguments: JSONObject) { require(!arguments.has("create")) { correction } }
            override fun effect(name: String, arguments: JSONObject) = WorkspaceToolEffect.REPEATABLE
            override fun origins() = JSONObject()
        }
        val catalog = ToolRegistry(ToolContext(binding { _, result -> observed += result }, platform), listOf(ToolProvider {
            listOf(object : ChatTool {
                override val spec = ToolSpec("card", "Write a card", emptyList())
                override fun execute(argumentsJson: String): String { executions++; return "saved" }
            })
        }), rejecting)
        val refused = catalog.executeTool(ToolCall("call-1", "card", """{"card":"调研/Orca","create":"# Orca"}"""), "execution-1", "request-1")
        assertEquals(ToolExecution.Status.FAILED, refused.execution.status)
        assertEquals("invalid_arguments", refused.execution.errorCode)
        assertTrue(refused.execution.text.contains(correction))
        assertEquals(0, executions)
        val corrected = catalog.executeTool(ToolCall("call-2", "card", """{"card":"调研/Orca","do":{"create":"# Orca"}}"""), "execution-2", "request-2")
        assertEquals(ToolExecution.Status.SUCCEEDED, corrected.execution.status)
        assertEquals(1, executions)
        assertEquals(listOf(ToolExecution.Status.FAILED, ToolExecution.Status.SUCCEEDED), observed.map { it.execution.status })
    }

    @Test fun aToolTheWorkspaceMayNotCallIsNotShownToTheModel() {
        val hidden = object : ChatTool {
            override val spec = ToolSpec("hidden", "Hidden", emptyList())
            override fun execute(argumentsJson: String) = "hidden"
        }
        val visible = object : ChatTool {
            override val spec = ToolSpec("visible", "Visible", emptyList())
            override fun execute(argumentsJson: String) = "visible"
        }
        val denying = object : WorkspaceToolAuthority {
            override fun requireEnabled(name: String) {
                if (name == "hidden") throw ToolProblem("permission", "工作区未授权")
            }
            override fun authorize(name: String, arguments: JSONObject) {}
            override fun effect(name: String, arguments: JSONObject) = WorkspaceToolEffect.REPEATABLE
            override fun origins() = JSONObject()
        }
        val catalog = ToolRegistry(ToolContext(binding { _, _ -> }, platform),
            listOf(ToolProvider { listOf(hidden, visible) }), denying)
        assertEquals(listOf("visible"), catalog.specs().map { it.name })
        assertEquals(listOf("visible"), catalog.declarations().map { it.name })
    }

    @Test fun replacingTheProviderKeepsTheCallerAndItsDeclarationAndUsesLiveAuthorization() {
        val sampleSpec = ToolSpec("read_sample", "Read a sample", emptyList())
        val observed = mutableListOf<Pair<ToolInvocation, ToolResult>>()
        var allowed = true
        var executions = 0
        fun factory(label: String) = ToolFactory { bound ->
            ToolRegistry(ToolContext(bound, platform), listOf(ToolProvider {
                listOf(object : ChatTool {
                    override val spec = sampleSpec
                    override fun execute(argumentsJson: String): String { executions++; return label }
                })
            }), authority)
        }
        val bound = binding { invocation, result -> observed += invocation to result }.copy(
            authorize = { _, _ -> if (!allowed) throw ToolProblem("permission", "revoked") }
        )
        fun invoke(catalog: ToolCatalog, id: String) = catalog.executeTool(ToolCall("call", sampleSpec.name, "{}"), id, "request")
        val first = factory("first").create(bound)
        val replacement = factory("second").create(bound)
        assertEquals(first.specs(), replacement.specs())
        assertEquals("first", invoke(first, "one").execution.text)
        assertEquals("second", invoke(replacement, "two").execution.text)
        allowed = false
        assertEquals(listOf(sampleSpec), replacement.specs())
        val rejected = invoke(replacement, "three")
        assertEquals(ToolExecution.Status.FAILED, rejected.execution.status)
        assertEquals("permission", rejected.execution.errorCode)
        assertEquals(2, executions)
        assertEquals(ToolInvocation("three", "request", "call", "read_sample") to rejected, observed.last())
    }

    @Test fun nestedCallsKeepTheirIdentitiesImagesReceiptsAndAuditEvenWhenAccessIsRevoked() {
        val recorded = mutableListOf<Pair<ToolInvocation, ToolResult>>()
        val audited = mutableListOf<String>()
        val image = ChatImage("sample.png", "image/png", "AA==")
        val proof = ToolReceipt("source", "sample", "revision")
        var allowed = true
        var sideEffects = 0
        val bound = binding { invocation, result -> recorded += invocation to result }.copy(
            authorize = { name, _ -> if (!allowed && name == "sample") throw ToolProblem("permission", "revoked") },
            aroundCall = { call, args, _, run -> audited += call.executionId; run(args) }
        )
        val provider = ToolProvider { context ->
            listOf(object : ChatTool {
                override val spec = ToolSpec("delegate_read", "Read using the sample tool", emptyList())
                override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
                override fun executeWithOutcome(argumentsJson: String) = context.nested("sample", JSONObject(), null).execution
            }, object : ChatTool {
                override val spec = ToolSpec("sample", "Read an in-memory sample", emptyList())
                override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
                override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                    sideEffects++
                    assertEquals("parent-1", context.operationId(JSONObject()))
                    context.delivered("card", CardSnapshot("Example", "body", "card", "report", emptyList()) { error("No originals") })
                    return ToolExecution("sample", receipts = listOf(proof))
                }
                override fun pictures() = listOf(image)
            })
        }
        val catalog = ToolRegistry(ToolContext(bound, platform), listOf(provider), authority)
        val call = ToolCall("caller", "delegate_read", "{}")
        catalog.executeTool(call, "parent", "inference")
        val (owner, result) = recorded.first()
        assertEquals(ToolInvocation("parent-1", "inference", "caller", "sample"), owner)
        assertEquals(listOf(image), result.pictures)
        assertEquals(listOf(proof), result.execution.receipts)
        assertEquals("frozen-revision", result.snapshots.single().packageRevision)
        assertEquals(listOf("parent-1", "parent"), recorded.map { it.first.executionId })
        allowed = false
        assertEquals("permission", catalog.executeTool(call, "revoked", "retry").execution.errorCode)
        assertEquals(emptyList<ChatImage>(), recorded[2].second.pictures)
        assertTrue(recorded[2].second.snapshots.isEmpty())
        assertEquals(listOf("parent", "parent-1", "revoked", "revoked-1"), audited)
        assertEquals(1, sideEffects)
    }

    private data class FailureCase(val label: String, val error: Exception, val code: String, val duringExecution: Boolean)

    /** L27: every failure a tool invocation can raise is a result the model can act on, never the end of the turn. */
    @Test fun everyToolInvocationFailureComesBackAsAFailedResultForTheModel() {
        val cases = listOf(
            FailureCase("file missing while authorizing", NoSuchFileException("/workspace/_test.md"), "not_found", false),
            FailureCase("invalid arguments while authorizing", IllegalArgumentException("字段 create 属于 do"), "invalid_arguments", false),
            FailureCase("permission denied while authorizing", ToolProblem("permission", "工作区未授权"), "permission", false),
            FailureCase("network failure while executing", NetworkException("连接中断"), "network", true),
            FailureCase("file missing while executing", NoSuchFileException("/workspace/gone.md"), "not_found", true),
            FailureCase("unexpected failure inside the tool", IllegalStateException("内部状态错误"), "tool_failure", true)
        )
        for (case in cases) {
            val observed = mutableListOf<ToolResult>()
            val authority = object : WorkspaceToolAuthority {
                override fun requireEnabled(name: String) {}
                override fun authorize(name: String, arguments: JSONObject) { if (!case.duringExecution) throw case.error }
                override fun effect(name: String, arguments: JSONObject) = WorkspaceToolEffect.REPEATABLE
                override fun origins() = JSONObject()
            }
            var executions = 0
            val catalog = ToolRegistry(ToolContext(binding { _, result -> observed += result }, platform), listOf(ToolProvider {
                listOf(object : ChatTool {
                    override val spec = ToolSpec("probe", "Probe one failure", emptyList())
                    override fun execute(argumentsJson: String): String {
                        executions++
                        if (case.duringExecution) throw case.error
                        return "ok"
                    }
                })
            }), authority)
            val result = catalog.executeTool(ToolCall("call-1", "probe", "{}"), "execution-${case.label}", "request")
            assertEquals(case.label, ToolExecution.Status.FAILED, result.execution.status)
            assertEquals(case.label, case.code, result.execution.errorCode)
            assertTrue(case.label, result.execution.text.contains(case.error.message.orEmpty()))
            assertEquals(case.label, if (case.duringExecution) 1 else 0, executions)
            assertEquals(case.label, 1, observed.size)
        }
    }

    @Test fun cancellationDuringAuthorizationOrExecutionStillEndsTheTurn() {
        for (duringExecution in listOf(false, true)) {
            val authority = object : WorkspaceToolAuthority {
                override fun requireEnabled(name: String) {}
                override fun authorize(name: String, arguments: JSONObject) {
                    if (!duringExecution) throw CancellationException("已取消")
                }
                override fun effect(name: String, arguments: JSONObject) = WorkspaceToolEffect.REPEATABLE
                override fun origins() = JSONObject()
            }
            val catalog = ToolRegistry(ToolContext(binding { _, _ -> }, platform), listOf(ToolProvider {
                listOf(object : ChatTool {
                    override val spec = ToolSpec("probe", "Probe cancellation", emptyList())
                    override fun execute(argumentsJson: String): String {
                        if (duringExecution) throw CancellationException("已取消")
                        return "ok"
                    }
                })
            }), authority)
            val failure = assertThrows(CancellationException::class.java) {
                catalog.executeTool(ToolCall("call-1", "probe", "{}"), "execution", "request")
            }
            assertEquals("已取消", failure.message)
        }
    }

    @Test fun aChangedHostBindingStillEndsTheTurnInsteadOfBecomingAToolResult() {
        val catalog = ToolRegistry(ToolContext(
            binding { _, _ -> }.copy(checkActive = { throw IllegalStateException("Workspace binding changed") }), platform
        ), listOf(ToolProvider {
            listOf(object : ChatTool {
                override val spec = ToolSpec("probe", "Probe a host abort", emptyList())
                override fun execute(argumentsJson: String) = "must not run"
            })
        }), authority)
        val failure = assertThrows(RuntimeException::class.java) {
            catalog.executeTool(ToolCall("call-1", "probe", "{}"), "execution", "request")
        }
        assertEquals("Workspace binding changed", failure.message)
    }

    @Test fun failureReasonsNeverCarryCredentialHeaders() {
        val secret = "sk-live-SECRET-123"
        val authority = object : WorkspaceToolAuthority {
            override fun requireEnabled(name: String) {}
            override fun authorize(name: String, arguments: JSONObject) {
                throw IOException("request failed Authorization: Bearer $secret; api_key=$secret")
            }
            override fun effect(name: String, arguments: JSONObject) = WorkspaceToolEffect.REPEATABLE
            override fun origins() = JSONObject()
        }
        val catalog = ToolRegistry(ToolContext(binding { _, _ -> }, platform), listOf(ToolProvider {
            listOf(object : ChatTool {
                override val spec = ToolSpec("probe", "Probe a credential-bearing failure", emptyList())
                override fun execute(argumentsJson: String) = "must not run"
            })
        }), authority)
        val result = catalog.executeTool(ToolCall("call-1", "probe", "{}"), "execution", "request")
        assertEquals("network", result.execution.errorCode)
        assertFalse(result.execution.text.contains(secret))
        assertTrue(result.execution.text.contains("<redacted>"))
    }
}
