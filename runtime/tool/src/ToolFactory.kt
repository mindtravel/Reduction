package com.mindtravel.reduction.runtime.tool

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.validateModelCalls
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.host.ToolTask
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.platform.PlatformProcesses
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

fun interface ToolProvider {
    fun tools(context: ToolContext): List<ChatTool>
}

fun interface ToolFactory {
    fun create(binding: ToolBinding): ToolCatalog
}

interface ToolCatalog : HarnessTools {
    fun specs(): List<ToolSpec>
    fun executeTool(call: ToolCall, executionId: String, requestId: String, diagnostic: DiagnosticSpan? = null): ToolResult
    fun summary(name: String, arguments: String): String
    fun requireEnabled(name: String)
    fun authorize(name: String, arguments: JSONObject)
    fun effect(name: String, arguments: JSONObject): WorkspaceToolEffect
    fun origins(): JSONObject

    override fun declarations() = specs()
    override fun prepare(calls: List<ToolCall>) {
        validateModelCalls(calls, specs(), ToolRequirement.AUTO)
    }
    override fun presentation(call: ToolCall) = ToolPresentation(summary(call.name, call.arguments))
    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
        val result = executeTool(call, executionId, requestId, null)
        val outcome = result.execution
        val succeeded = outcome.status == ToolExecution.Status.SUCCEEDED
        return HarnessToolResult(outcome.text, succeeded, outcome.errorCode, result.pictures,
            if (succeeded && outcome.awaitingNotification) requireNotNull(outcome.notificationProject) else null,
            completion = outcome.completion)
    }
}

data class ToolInvocation(val executionId: String, val requestId: String, val callId: String, val tool: String)
data class ToolCardSnapshot(val id: String, val title: String, val sha256: String, val packageRevision: String)
data class ToolResult(val execution: ToolExecution, val pictures: List<ChatImage>, val snapshots: List<ToolCardSnapshot>)

class ToolMaterials(val objectDirectory: File, source: JSONObject) {
    private val encoded: String
    init {
        require(source.keySet().all { it == "sources" || it == "chatAttachments" }) { "Unexpected workspace material field" }
        val sources = source.optJSONArray("sources") ?: JSONArray()
        require(!source.has("sources") || source.get("sources") is JSONArray)
        require((0 until sources.length()).none { sources.getJSONObject(it).has("reportProject") }) {
            "Workspace inputs must be archived originals"
        }
        encoded = source.toString()
    }
    fun snapshot() = JSONObject(encoded)
}

data class ToolWorkRecord(
    val directory: File,
    val current: () -> JSONObject,
    val update: ((JSONObject) -> Unit) -> JSONObject
)

/** The host supplies only workspace facts, capabilities and receipt storage. All authorization callbacks are live. */
data class ToolBinding(
    val project: String,
    val workspace: WorkspaceAccess,
    val executionDirectory: File,
    val stateDirectory: File,
    /** The task's stable read-only material directory, shared by every command in the task. */
    val inputDirectory: File = File(stateDirectory, "input"),
    val materials: ToolMaterials,
    val signal: CancelSignal,
    val grants: () -> WorkspaceGrant,
    val checkActive: () -> Unit,
    val authorize: (String, JSONObject) -> Unit,
    val nestedExecutionId: (ToolInvocation, Int) -> String,
    val operationId: (ToolInvocation, JSONObject) -> String,
    val freezeCard: (String, CardSnapshot) -> ToolCardSnapshot,
    val recordOutcome: ((ToolInvocation, ToolResult) -> Unit)? = null,
    val protectedRoots: List<File> = emptyList(),
    val environment: () -> Map<String, String> = { emptyMap() },
    /** The shell default shown to the model in the environment facts. */
    val shellDefaultTimeoutSeconds: Int = 35,
    val processStarted: (() -> Unit)? = null,
    val diagnostic: DiagnosticSpan? = null,
    val aroundCall: ((ToolInvocation, String, DiagnosticSpan?, (String) -> ToolExecution) -> ToolExecution)? = null,
    val workRecord: ToolWorkRecord? = null,
    /** The ticket's workspace names; empty means the ticket named none. */
    val workspaces: () -> List<String> = { emptyList() },
    /** The ticket authorization carrying groups; null keeps the legacy workspace-only gate. */
    val ticketGrant: (() -> TicketGrant)? = null,
    /** The main session reads every authorized folder by name and never writes one. */
    val main: Boolean = false,
    /** The assistant reply whose card edits fold into one undo entry; empty keeps each edit alone. */
    val replyKey: () -> String = { "" },
    /** False for the orchestrator, nested workers and inactive assignments. */
    val assignedWorker: () -> Boolean = { false },
    /** The task this tool binding belongs to, when it runs for one. */
    val task: ToolTask? = null,
    /** Opens Settings at the connect accounts block or one row; main session only. */
    val openSettings: ((String) -> Boolean)? = null
)

/** The provider may dispatch a nested call only during an outstanding invocation on this context. */
class ToolContext(val binding: ToolBinding, val platform: PlatformProcesses) {
    val workspace get() = binding.workspace
    val signal get() = binding.signal

    internal class Active(val invocation: ToolInvocation, val nestedCall: Boolean) {
        var nested = 0
        var executed = false
        val snapshots = mutableListOf<ToolCardSnapshot>()
    }
    private val active = ThreadLocal<Active>()
    private var catalog: ToolCatalog? = null

    internal fun bind(owner: ToolCatalog) {
        check(catalog == null) { "Workspace tool context is already bound" }
        catalog = owner
    }

    internal fun <T> withInvocation(invocation: ToolInvocation, run: (Active) -> T): T {
        val previous = active.get()
        val current = Active(invocation, nestedCall = previous != null)
        active.set(current)
        try { return run(current) } finally {
            if (previous == null) active.remove() else active.set(previous)
        }
    }

    internal fun current() = checkNotNull(active.get()) { "Tool has no owning invocation" }

    fun operationId(arguments: JSONObject) = binding.operationId(checkNotNull(active.get()).invocation, arguments)

    fun delivered(id: String, snapshot: CardSnapshot?) {
        if (snapshot != null) checkNotNull(active.get()).snapshots += binding.freezeCard(id, snapshot)
    }

    fun nested(name: String, arguments: JSONObject, diagnostic: DiagnosticSpan?): ToolResult {
        val parent = checkNotNull(active.get()) { "Nested tool has no owning invocation" }
        val id = binding.nestedExecutionId(parent.invocation, ++parent.nested)
        return checkNotNull(catalog).executeTool(ToolCall(parent.invocation.callId, name, arguments.toString()),
            id, parent.invocation.requestId, diagnostic)
    }
}
