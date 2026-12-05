package com.mindtravel.reduction.app.desktopsuperagent.superagent

/** A workspace hands work to another workspace; it never sends a request back to itself. */
internal object WorkspaceRequestGuard {
    fun requireOtherWorkspace(source: String, target: String) {
        require(target != source) { "工作区不能把工作交给自己" }
    }
}
