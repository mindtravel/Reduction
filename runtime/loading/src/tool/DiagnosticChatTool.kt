package com.mindtravel.reduction.core.tool

import com.mindtravel.reduction.runtime.diagnostics.DiagnosticSpan

/** Optional explicit call ownership for plugin adapters; no thread/global context inference. */
interface DiagnosticChatTool : ChatTool {
    val diagnosticPluginId: String
    fun executeWithDiagnostic(argumentsJson: String, diagnostic: DiagnosticSpan): ToolExecution
}
