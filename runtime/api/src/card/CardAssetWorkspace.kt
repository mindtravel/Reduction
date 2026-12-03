package com.mindtravel.reduction.runtime.api.card

import java.io.InputStream

/**
 * Host-owned resolution of a workspace-reference CARD asset.
 *
 * The card stores only the opaque asset ID. A desktop host maps it back to a live workspace
 * file and decides whether the link is currently usable. Callers that have no implementation
 * see [CardAssetWorkspaceResolution.Unknown] and must not invent a path or a link.
 */
interface CardAssetWorkspace {
    fun resolve(workspaceId: String, relativePath: String): CardAssetWorkspaceResolution

    /** Open the original bytes for export. Return null when the file is unavailable. */
    fun open(workspaceId: String, relativePath: String): InputStream?
}

sealed interface CardAssetWorkspaceResolution {
    data class Available(val link: String) : CardAssetWorkspaceResolution
    data object Missing : CardAssetWorkspaceResolution
    data object Unknown : CardAssetWorkspaceResolution
}
