package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerChildren
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerJobs
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAttachmentCapture
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.tool.ToolFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRunnerFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceRepository
import java.io.File
import java.util.concurrent.Executor as IoExecutor
import org.json.JSONObject

/** Authorization and settings a bound workspace asks for. Every call only reads. */
class WorkspaceHostAuthority(
    /** Current saved settings; a pure read. */
    val settings: () -> AppSettings,
    /** The workspace's current grant; a pure read. */
    val grants: () -> WorkspaceGrant,
    /** Refuses work when the binding or the person's authorization changed; throws, writes nothing. */
    val checkCurrent: (DesktopWorkspaceBinding) -> Unit,
    /** The persisted authorization for a ticket; may create its one sidecar record (side effect); null keeps the legacy workspace-only gate. */
    val ticketGrant: ((Ticket?) -> TicketGrant)? = null,
    /** The ticket's persisted workspace names; empty means the ticket named none. Pure read. */
    val ticketWorkspaces: (Ticket) -> List<String> = { emptyList() },
    /** The deliverable kinds the master declared when accepting this ticket. Pure read. */
    val ticketDeliverables: (Ticket) -> List<String> = { emptyList() },
)

/** The models this workspace calls and the person's conversation it reads from and writes back into. */
class WorkspaceHostSessions(
    /** Opens model sessions for the master and workers; calls the provider. */
    val gateway: ChatGateway,
    /** Authenticates the caller and supplies the original message; reads the library in its own transaction. */
    val ingress: AssistantIngressHost,
    /** Captures chat attachments for a ticket; reads stored blobs. */
    val attachments: WorkspaceAttachmentCapture,
    /** Runs once when the runtime exists, before its master session starts; registers host state (side effect). */
    val onOpen: (WorkspaceRuntime) -> Unit,
    /** Builds a session's system prompt; a pure read. */
    val prompt: (WorkspaceRuntime, SessionInfo) -> String,
    /** Validates conversation text before it is sent; pure, throws on invalid text. */
    val validateImText: (String) -> String,
)

/** Persisted stores and card tools a workspace reads and writes through. */
class WorkspaceHostStorage(
    /** The one personal library originals live in; transactional reads and writes. */
    val originals: PersonalStore,
    /** The workspace's task store; reads and writes. */
    val repository: WorkspaceRepository,
    /** Builds the native tools a session may call; may register business tools (side effect). */
    val toolFactory: ToolFactory,
    /** Stable ID of the unique card at the full path. */
    val cardId: (String) -> String?,
    val missingCardDelivery: (List<String>, List<String>) -> String? = { _,_ -> null },
)

/** Diagnostic spans and observations a workspace records. */
class WorkspaceHostDiagnostics(
    /** Opens a span for a session and registers it in the diagnostic log (side effect). */
    val span: (SessionInfo) -> DiagnosticSpan,
    /** Records an observation or event; writes the log and may notify the conversation (side effect). */
    val observation: (SessionInfo?, String, JSONObject) -> Unit,
    /** States a host-level cause in the conversation instead of the model wording it; writes a message (side effect). */
    val hostCause: (String) -> Unit,
    /** Writes a host fact with no master turn straight into the conversation (side effect). */
    val hostNotice: (String) -> Unit,
)

/** The platform and process environment a workspace's executor runs in. */
class WorkspaceHostExecution(
    /** The host OS/platform boundary; pure reads plus explicit open actions. */
    val platform: CompanyPlatform,
    /** Starts prepare and verify commands for a ticket. */
    val commandRunner: WorkspaceCommandRunnerFactory,
    /** Application paths the executor must never write into; a pure list. */
    val protectedRoots: List<File>,
    /** Builds the command access for a ticket; checks the current authorization. */
    val commandAccess: (WorkspaceRuntime, WorkspaceCommandRequest) -> WorkspaceCommandAccess,
    /** Executor for blocking host work. */
    val io: IoExecutor,
    /** Extra ambient variables a worker process receives; a pure map. */
    val workerEnvironment: Map<String, String>,
    /** Optional background job owner. */
    val jobs: WorkerJobs?,
    /** Optional subagent owner. */
    val children: WorkerChildren?,
    /** Whether this host starts and owns its own shell jobs. */
    val enableShellJobs: Boolean = false,
    /** Whether this host starts and owns its own subagents. */
    val enableSubagents: Boolean = false,
)

/** Tools a harness adds to, or narrows from, what the engine offers a session. */
class WorkspaceHostTools(
    /** Builds the engine's orchestration tools for a session; pure construction. */
    val orchestration: (WorkspaceRuntime, SessionInfo, CancelSignal, ((Ticket, String) -> Unit)?) -> HarnessTools,
    /** Narrows or decorates the offered tools; pure construction. */
    val wrap: (WorkspaceRuntime, SessionInfo, HarnessTools) -> HarnessTools = { _, _, tools -> tools },
)
