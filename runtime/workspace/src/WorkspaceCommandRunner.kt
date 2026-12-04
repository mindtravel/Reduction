package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONObject

fun interface WorkspaceCommandRunner {
    fun execute(kind: String, directory: String, argv: List<String>, environment: Map<String, String>,
                signal: CancelSignal, timeout: Long, access: WorkspaceCommandAccess): WorkspaceCommandResult
}

fun interface WorkspaceCommandRunnerFactory {
    fun create(recordResult: (WorkspaceCommandResult) -> Unit, recordTransport: (JSONObject) -> Unit): WorkspaceCommandRunner
}
