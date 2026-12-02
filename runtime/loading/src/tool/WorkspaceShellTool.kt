package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONObject

interface WorkspaceShellTool : ChatTool {
    var processStarted: (() -> Unit)?
    fun beginNode()
    var diagnostic: DiagnosticSpan?
    fun environment(): JSONObject
}
