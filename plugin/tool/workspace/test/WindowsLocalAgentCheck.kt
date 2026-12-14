package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.permissions.*
import com.mindtravel.reduction.runtime.platform.PlatformProcesses
import com.mindtravel.reduction.runtime.platform.WorkspaceSandboxFactory
import com.mindtravel.reduction.runtime.tool.*
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import org.json.JSONObject
import java.io.File
import java.util.ServiceLoader

/** Run only from dev/checks/platform/windows/local-agent.mjs, never on a real project. */
object WindowsLocalAgentCheck {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args.single()).canonicalFile
        check(root.name.startsWith("reduction-agent-") && File(root,"codex.exe").canonicalPath == System.getenv("REDUCTION_CODEX_EXE"))
        val state = File(root,"state").apply { check(mkdir()) }
        val draft = File(root,"draft")
        check(File(draft,"sum.cjs").readText()=="module.exports=(a,b)=>a-b;")
        val sandbox = ServiceLoader.load(WorkspaceSandboxFactory::class.java).single().create({ error("WSL") },state)
        val grant = TicketGrant(WorkspaceGrant(personal=true),groups=TicketGrant.WORKER_GROUPS)
        var assigned = true
        val recorded = mutableListOf<String>()
        val binding = ToolBinding("fixture",WorkspaceAccess(root.path,false,emptyList()),draft,state,
            ToolMaterials(File(state,"objects"),JSONObject()),CancelSignal(),{grant.workspace},{},{_,_->},
            {_,_->error("nested")},{_,_->error("write")},{_,_->error("card")},
            recordOutcome={invocation,_->recorded.add(invocation.executionId)},
            ticketGrant={grant},assignedWorker={assigned})
        val context = ToolContext(binding,object : PlatformProcesses { override fun localPath(path:String) = File(path) })
        val catalog = WorkspaceTools(binding.grants,{}, {grant})
        val shell = object : WorkspaceShellTool {
            override var diagnostic: DiagnosticSpan? = null
            override var processStarted: (() -> Unit)? = null
            override val metadata = CapabilityMetadata(provider=CapabilityProvider.WORKSPACE)
            override val spec = ToolSpec("shell","fixture", emptyList())
            override fun execute(argumentsJson: String) = error("No shell fallback")
            override fun environment() = JSONObject()
            override fun beginNode() = Unit
        }
        val read = object : ChatTool {
            override val spec = ToolSpec("read","fixture",emptyList())
            override fun execute(argumentsJson: String) = error("No reads")
        }
        val files = WorkspaceFileToolProvider(catalog,shell,read,WorkspaceSummaries(File(state,"notes")),sandbox)
        val registry = ToolRegistry(context,listOf(files),catalog)
        sandbox.reconcile(listOf(AuthorizedRoot(draft,true)),listOf(state))
        try {
            check(registry.specs().any { it.name=="local_agent" }) { "LT02" }
            val call = ToolCall("call","local_agent","""{"agent":"codex","task":"repair sum"}""")
            registry.prepare(listOf(call))
            val result = registry.executeTool(call,"execution","request").execution
            check(result.status == ToolExecution.Status.SUCCEEDED && JSONObject(result.text).getString("state")=="REVIEW") {
                "LT06: ${result.errorCode}"
            }
            check(recorded==listOf("execution") && File(draft,"sum.cjs").isFile)
            assigned = false
            check(registry.specs().none { it.name=="local_agent" }) { "LT03" }
        } finally {
            sandbox.reconcile(emptyList(),emptyList())
        }
    }
}
