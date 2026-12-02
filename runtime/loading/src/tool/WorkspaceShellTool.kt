package com.mindtravel.reduction.core.tool

import com.mindtravel.reduction.runtime.diagnostics.DiagnosticSpan
import org.json.JSONObject

interface WorkspaceShellTool : ChatTool {
    var processStarted: (() -> Unit)?
    fun beginNode()
    var diagnostic: DiagnosticSpan?
    fun environment(): JSONObject
}
