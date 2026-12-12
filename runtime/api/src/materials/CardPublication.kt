package com.mindtravel.reduction.runtime.api.materials

import java.io.InputStream

/** Blob, card and receipt writes on a single physical transaction. */
interface CardPublishTransaction {
    fun meta(key: String): String?
    fun setMeta(key: String, value: String?)
    fun card(id: CardId): Card?
    fun put(row: Card)
    fun putBlob(input: InputStream): BlobHash
}

interface CardPublication {
    fun <T> withCardTransaction(action: CardPublishTransaction.() -> T): T
}

/** Personal material explicitly selected for a workspace, plus the original byte stream. */
interface WorkspaceCardStore : CardPublication {
    fun cards(): List<Card>
    fun openOriginal(id: AttachmentId): InputStream
    fun lifecycleRevision(card: Card): String
}
