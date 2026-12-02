package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.core.tool.ChatTool

/** A host-bound tool must recheck its scope before related reads or dispatches. */
interface ScopedAssistantTool : ChatTool {
    fun checkAccess()
}
