package com.mindtravel.reduction.core.tool

import com.mindtravel.reduction.core.CancelSignal

/** Creates per-ticket tools. The caller rechecks role, workspace and settings before execution. */
interface WorkspaceBuiltinTools {
    fun calculator(): ChatTool
    fun publicRepository(cancellation: CancelSignal): ChatTool
}
