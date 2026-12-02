package com.mindtravel.reduction.workspace.tools

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.runtime.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import java.io.File
import org.json.JSONObject
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.core.tool.WorkspaceShellTool
import com.mindtravel.reduction.core.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.tool.ToolContext
import com.mindtravel.reduction.runtime.tool.ToolProvider

interface WorkspaceCardCommand {
    fun beginNode()
    fun execute(frame: JSONObject, diagnostic: DiagnosticSpan? = null): ToolExecution
}

class WorkspaceFileToolProvider(
    private val catalog: WorkspaceToolCatalog,
    val shell: WorkspaceShellTool,
    private val read: ChatTool
) : ToolProvider {
    companion object {
        fun cardCommand(dispatch: (JSONObject, DiagnosticSpan?) -> ToolExecution): WorkspaceCardCommand = ReductionCardCli(dispatch)

        fun discardInputs(folder: File) = WorkspaceBash.discardInputs(folder)

        fun shell(
            platform: CompanyPlatform, cancellation: CancelSignal, checkAccess: () -> Unit,
            privateRoots: List<File>, ticketFolder: File, originals: WorkspaceShellInputs,
            cardsAvailable: () -> Boolean, cardCall: (JSONObject, DiagnosticSpan?) -> ToolExecution,
            mayManageWorkspace: () -> Boolean = { false }, updateWorkspaceAccess: ((Boolean) -> Unit)? = null,
            workingDirectory: File? = null, environmentVariables: () -> Map<String, String> = { emptyMap() },
            onUnconfirmedStop: (() -> Unit)? = null, supervisor: WorkspaceCommandSupervisor = WorkspaceBash.supervisor(platform)
        ): WorkspaceShellTool = WorkspaceBash(platform, cancellation, checkAccess, privateRoots, ticketFolder,
            originals, cardsAvailable, cardCommand(cardCall), mayManageWorkspace, updateWorkspaceAccess, workingDirectory,
            environmentVariables, onUnconfirmedStop, supervisor)
    }

    override fun tools(context: ToolContext): List<ChatTool> {
        catalog.registerFileTools(shell, read, context.binding.grants)
        return catalog.tools.filter { it.spec.name == shell.spec.name || it.spec.name == read.spec.name }
    }
}
