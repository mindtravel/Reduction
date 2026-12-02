package com.mindtravel.reduction.core.workflow

/** Revalidates the caller's grant while performing the protected operation. */
interface WorkspaceAuthorization {
    fun <T> withCurrent(action: () -> T): T
}
