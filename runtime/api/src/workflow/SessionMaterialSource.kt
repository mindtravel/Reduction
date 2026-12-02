package com.mindtravel.reduction.runtime.api.workflow

/** Read-only session materials explicitly chosen for a workspace ticket. */
interface SessionMaterialSource {
    fun sessions(): String
    fun copySession(session: String, write: (String) -> Unit): Int
}
