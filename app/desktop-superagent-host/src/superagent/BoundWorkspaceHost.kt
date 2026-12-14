package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import java.io.File
import org.json.JSONObject

/** A Desktop-owned mount identity, including the original conversation's library. */
data class DesktopWorkspaceBinding(val project:String,val workspace:AssistantWorkspaceRef,val root:File,val libraryId:String,
    val authorizationId:String=workspace.bindingId,
    val stateDirectoryName:String=key("desktop-superagent",libraryId,workspace.id,workspace.bindingId)) {
    init {
        require(project.isNotBlank() && libraryId.isNotBlank() && authorizationId.isNotBlank());require(root.isAbsolute)
        require(Regex("[a-f0-9]{32}").matches(stateDirectoryName)) { "Invalid workspace state directory identity" }
    }
}

/** Capabilities of the authenticated workspace opened by the desktop runtime manager. */
interface BoundWorkspaceHost : WorkspaceRuntimeHost {
    val binding: DesktopWorkspaceBinding
    val assistantIngress: AssistantIngressHost
    fun publicEnvironment(runtime: WorkspaceRuntime, ticket: Ticket? = null): List<PromptVariable>
    fun modelsView(provider: String? = null): JSONObject
    fun validateRoleModel(runtime: WorkspaceRuntime, role: SessionRole, candidate: RoleModel)
    /** The folder a delivered `file` lives in, under the current binding. */
    fun workspaceRoot(): File
    /** The draft folder a delivered `attachment` lives in, under the current binding. */
    fun executionDirectory(path: String): File
}
