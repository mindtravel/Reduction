package com.mindtravel.reduction.runtime.api.workflow

/** Host capabilities used by conversation tools in addition to the paired task protocol. */
interface AssistantTaskHarness<in Access, out Binding, in Settings> : TaskHarness, FolderTaskFacts {
    fun bindAssistant(origin: DispatchOrigin?, turn: String, access: Access, target: String,
                      notify: Boolean = true, authority: WorkspaceAuthorization? = null): Binding
    fun updatePermissions(current: Settings, proposed: Settings, save: () -> Unit) = save()
}
