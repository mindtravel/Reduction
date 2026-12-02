package com.mindtravel.reduction.card.tools.workspace

import com.mindtravel.reduction.runtime.platform.CardRuntime

import com.mindtravel.reduction.runtime.materials.BlobHash

import com.mindtravel.reduction.card.tools.CardSources
import com.mindtravel.reduction.card.tools.CardTool

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.cards.library.CardRepository
import com.mindtravel.reduction.personal.*
import org.json.JSONArray
import java.io.File

/** The staff card tool sees only its project's staging library. Publishing is a separate desktop UI action. */
class WorkspaceCardTools(
    private val runtime: CardRuntime,
    private val directory: File,
    private val sources: CardSources,
    private val privacy: PublicCardPrivacy = desktopPublicPrivacy()
) {
    fun forWorkspace(settings: WorkspaceDirectoryGrants, project: String, root: File): CardTool {
        val scope = BlobHash.of(JSONArray(listOf(project, root.canonicalPath)).toString().toByteArray()).value
        val local = File(directory, scope)
        val cards = CardRepository(PersonalStore(JdbcLedger(File(local, "work.sqlite3"))), File(local, "cards"))
        return CardTool(cards, CardFiles(runtime, cards, File(local, "exports"), privacy), settings, sources, libraryRoot = root)
    }
}

