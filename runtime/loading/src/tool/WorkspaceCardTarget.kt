package com.mindtravel.reduction.runtime.loading.tool

import java.io.File

class WorkspaceCardTarget(val reference: String, val id: String?, val path: String, val aliases: Set<String>,
                                       val source: File?, val requireCurrent: (String) -> Unit,
                                       val runBound: (String?, () -> ToolExecution) -> ToolExecution)
