package com.mindtravel.reduction.core.tool

/** A workspace registers the search tool and rechecks its original binding before each call. */
interface WorkspaceSearchBinding {
    val tool: ChatTool
    val origin: String
    val available: () -> Boolean
}
