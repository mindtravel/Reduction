package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardPublication
import java.io.InputStream

/** Card storage and document rules used when a workspace publishes an approved delivery. */
interface WorkspaceCardLibrary : CardPublication {
    fun resolve(reference: String): Card?
    fun pathOf(reference: String): String
    fun document(name: String): String?
    fun isProgramCard(reference: String): Boolean
    fun agentEditable(reference: String, creatingDraft: Boolean = false)
    fun normalizeDocument(value: String): String
    fun documentFromMarkdown(value: String): String
    fun submitCardWrite(requestJson: String): String
    fun openOriginal(id: AttachmentId): InputStream
}
