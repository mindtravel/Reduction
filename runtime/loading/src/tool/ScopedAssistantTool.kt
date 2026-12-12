package com.mindtravel.reduction.runtime.loading.tool



/** A host-bound tool must recheck its scope before related reads or dispatches. */
interface ScopedAssistantTool : ChatTool {
    fun checkAccess()
}
