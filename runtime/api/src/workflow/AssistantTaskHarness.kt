package com.mindtravel.reduction.runtime.api.workflow

/** Host capabilities used by conversation tools in addition to the paired task protocol. */
interface AssistantTaskHarness<in Access, out Binding, in Settings, in Target> : TaskHarness {
    fun bindAssistant(origin: ChiefDispatchOrigin?, turn: String, access: Access, target: String,
                      notify: Boolean = true, authority: WorkspaceAuthorization? = null): Binding
    fun activity(limit: Int): String
    fun activityDetail(target: Target): String
    fun updatePermissions(current: Settings, proposed: Settings, save: () -> Unit) = save()
}
