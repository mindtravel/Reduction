package com.mindtravel.reduction.runtime.api.workflow

/** Revalidates the caller's grant while performing the protected operation. */
interface WorkspaceAuthorization {
    fun <T> withCurrent(action: () -> T): T
}
