package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.plugin.tool.workspace.cards.ReductionCardCli
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import java.io.File
import org.json.JSONObject
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceShellTool
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummaries
import com.mindtravel.reduction.runtime.tool.ToolContext
import com.mindtravel.reduction.runtime.tool.ToolProvider

interface WorkspaceCardCommand {
    fun beginNode()
    fun execute(frame: JSONObject, diagnostic: DiagnosticSpan? = null): ToolExecution
}

class WorkspaceFileToolProvider(
    private val catalog: WorkspaceToolCatalog,
    val shell: WorkspaceShellTool,
    private val read: ChatTool,
    private val summaries: WorkspaceSummaries
) : ToolProvider {
    companion object {
        /** The Shell declaration the host registers, for declaration snapshots outside this module. */
        val shellSpecification get() = WorkspaceBash.specification

        fun cardCommand(dispatch: (JSONObject, DiagnosticSpan?) -> ToolExecution): WorkspaceCardCommand = ReductionCardCli(dispatch)

        fun discardInputs(folder: File) = WorkspaceBash.discardInputs(folder)

        fun shell(
            platform: CompanyPlatform, cancellation: CancelSignal, checkAccess: () -> Unit,
            privateRoots: List<File>, ticketFolder: File, originals: WorkspaceShellInputs,
            cardsAvailable: () -> Boolean, cardCall: (JSONObject, DiagnosticSpan?) -> ToolExecution,
            workingDirectory: File,
            mayManageWorkspace: () -> Boolean = { false }, updateWorkspaceAccess: ((Boolean) -> Unit)? = null,
            environmentVariables: () -> Map<String, String> = { emptyMap() },
            onUnconfirmedStop: (() -> Unit)? = null, stateDirectory: File? = null,
            sandbox: WorkspaceSandbox = WorkspaceBash.sandbox(platform),
            shellDefaultTimeoutSeconds: Int = 35, shellMaximumTimeoutSeconds: Int = 300
        ): WorkspaceShellTool = WorkspaceBash(sandbox, cancellation, checkAccess, privateRoots, ticketFolder,
            originals, cardsAvailable, cardCommand(cardCall), mayManageWorkspace, updateWorkspaceAccess, workingDirectory,
            environmentVariables, onUnconfirmedStop, stateDirectory, shellDefaultTimeoutSeconds, shellMaximumTimeoutSeconds)
    }

    override fun tools(context: ToolContext): List<ChatTool> {
        catalog.registerFileTools(shell, read)
        // The personal profile's description is fixed, so only the other workspaces keep a summary.
        val summary = if (context.binding.grants().personal) null else WorkspaceSummaryTool(summaries, context.binding.project)
        summary?.let { catalog.register(it, "workspace", effect = { WorkspaceToolEffect.REPEATABLE }) }
        val names = setOfNotNull(shell.spec.name, read.spec.name, summary?.spec?.name)
        return catalog.tools.filter { it.spec.name in names }
    }
}
