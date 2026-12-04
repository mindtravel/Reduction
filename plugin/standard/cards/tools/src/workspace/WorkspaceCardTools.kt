package com.mindtravel.reduction.plugin.standard.cards.tools.workspace

import com.mindtravel.reduction.runtime.platform.CardRuntime

import com.mindtravel.reduction.runtime.api.materials.BlobHash

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONArray
import java.io.File

/** The worker card tool sees only its project's staging library. Publishing is a separate desktop UI action. */
class WorkspaceCardTools(
    private val runtime: CardRuntime,
    private val directory: File,
    private val sources: CardSources,
    private val prompts: PromptCatalog,
    private val privacy: PublicCardPrivacy = desktopPublicPrivacy(),
    private val slicer: CardPageSlicer? = null
) {
    fun forWorkspace(settings: WorkspaceDirectoryGrants, project: String, root: File): CardTool {
        val scope = BlobHash.of(JSONArray(listOf(project, root.canonicalPath)).toString().toByteArray()).value
        val local = File(directory, scope)
        val cards = CardRepository(PersonalStore(JdbcLedger(File(local, "work.sqlite3"))), File(local, "cards"))
        return CardTool(cards, CardFiles(runtime, cards, File(local, "exports"), privacy, slicer), settings, sources, prompts,
            libraryRoot = root, slicer = slicer)
    }
}

