package com.mindtravel.reduction.harness.materials

import com.mindtravel.reduction.runtime.materials.AttachmentId
import com.mindtravel.reduction.runtime.materials.Card
import com.mindtravel.reduction.runtime.materials.CardId
import com.mindtravel.reduction.runtime.materials.WorkspaceCardStore
import java.io.File
import java.io.InputStream

object WorkspaceCardExchange {
    fun packages(folder: File) = FrozenCards(File(folder, "deliveries"))

    fun freezeDelivery(folder: File, card: Card, openOriginal: (AttachmentId) -> InputStream): String =
        packages(folder).freeze(card, openOriginal)

    fun publish(folder: File, ticket: String, revision: String, target: WorkspaceCardStore): CardId =
        packages(folder).publish(revision, ticket, target)
}
