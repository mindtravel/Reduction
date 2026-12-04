package com.mindtravel.reduction.plugin.harness.legacy.host.workspace

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.plugin.harness.legacy.host.management.ManagementJournal
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticRecorder

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.permissions.WorkspaceOfficeSettings
import com.mindtravel.reduction.runtime.loading.tool.PdfSource
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardAuthorization
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardPlan
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceShellTool
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import org.json.JSONObject
import java.io.File

/** Capabilities supplied when a desktop assembles the legacy task harness. */
interface LegacyWorkspaceServices {
    fun ticketStore(directory: File, topics: TicketTopics, artifacts: (JSONObject) -> WorkspaceArtifactAccess?): ChiefTickets
    fun journal(directory: File): ManagementJournal
    fun context(previewSize: Int, pages: com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages? = null): TicketContext
    fun publishPaper(library: com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary, identifier: String, file: java.nio.file.Path, sha256: String): String
    fun promptBody(id: String): String
    fun promptSource(id: String): String
    val diagnostics: DiagnosticRecorder?
    fun logMessage(message: String)
    val configDirectory: File
    fun localPath(path: String): File
    fun openFolder(folder: File)
    fun workspace(project: String, root: File): LegacyWorkAccess
    fun discardShellInputs(folder: File)
}

/** One mount and its live grant; composition binds concrete providers for each running ticket. */
interface LegacyWorkAccess {
    val authorization: WorkspaceCardAuthorization
    fun factory(resources: TicketToolResources): com.mindtravel.reduction.runtime.tool.ToolFactory
}

/** The providers receive ticket-owned inputs and commit hooks, never a ChiefOffice or its database. */
class TicketToolResources(
    val settings: WorkspaceOfficeSettings,
    val ticketFolder: File,
    val originals: TaskOriginals,
    val ticket: JSONObject,
    val current: () -> JSONObject,
    val save: ((JSONObject) -> Unit) -> JSONObject,
    val retry: com.mindtravel.reduction.runtime.api.ToolOperationRetry,
    val scope: () -> String,
    val paperEnabled: () -> Boolean,
    val discoveryEnabled: () -> Boolean,
    val prepareResearch: (JSONObject) -> JSONObject,
    val materials: TicketMaterialAccess,
    val workspacePage: (String, Int) -> JSONObject,
    val filePdf: (String, (PdfSource) -> ToolExecution) -> ToolExecution,
    val reconcileCard: (String, String?) -> Unit,
    val removeDelivery: (String) -> Unit,
    val requireAttempt: () -> Unit,
    val checkShell: () -> Unit,
    val mayManageWorkspace: () -> Boolean,
    val updateWorkspaceAccess: ((Boolean) -> Unit)?,
    val unconfirmedShell: () -> Unit,
    val bound: (WorkspaceShellTool, WorkspaceCardPlan) -> Unit,
)

class TicketMaterialAccess(
    val readPage: (String, String, JSONObject, Int) -> JSONObject,
    val readOriginal: (String, String, JSONObject, String, Long) -> JSONObject,
    val organize: (String, String, org.json.JSONArray, JSONObject, (JSONObject) -> String) -> org.json.JSONArray,
    val propose: (JSONObject) -> String,
    val canRead: () -> Boolean,
    val canOrganize: () -> Boolean,
)
