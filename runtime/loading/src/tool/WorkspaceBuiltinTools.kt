package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.CancelSignal

/** Creates per-ticket tools. The caller rechecks role, workspace and settings before execution. */
interface WorkspaceBuiltinTools {
    fun calculator(): ChatTool
    fun publicRepository(cancellation: CancelSignal): ChatTool
}
