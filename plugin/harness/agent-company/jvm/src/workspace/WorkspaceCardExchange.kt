package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.chief.FrozenCards
import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.feature.article.PublicCardPrivacy
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.personal.*
import org.json.JSONArray
import java.io.File

/** The staff card tool sees only its project's staging library. Publishing is a separate desktop UI action. */
class WorkspaceCardTools(
    private val directory: File,
    private val sources: CardSources,
    private val privacy: PublicCardPrivacy = desktopPublicPrivacy()
) {
    fun forWorkspace(settings: AppSettings, project: String, root: File): CardTool {
        val scope = BlobHash.of(JSONArray(listOf(project, root.canonicalPath)).toString().toByteArray()).value
        val local = File(directory, scope)
        val cards = CardRepository(PersonalStore(JdbcLedger(File(local, "work.sqlite3"))), File(local, "cards"))
        return CardTool(cards, CardFiles(cards, File(local, "exports"), privacy), settings, sources, libraryRoot = root)
    }
}

internal object WorkspaceCardExchange {
    fun packages(folder: File) = FrozenCards(File(folder, "deliveries"))
    fun freezeDelivery(folder: File, card: CardSnapshot): String {
        val selected = Card(CardId(card.cardId), card.title.substringAfterLast('/'), card.title.substringBeforeLast('/', ""),
            card.document, purpose = card.purpose, attachments = card.attachments)
        return packages(folder).freeze(selected, card.openOriginal)
    }
    fun publish(folder: File, ticket: String, revision: String, target: PersonalStore): CardId =
        packages(folder).publish(revision, ticket, target)
}
