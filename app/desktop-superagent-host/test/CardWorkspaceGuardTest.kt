package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.work.DesktopWorkspaceProviders
import com.mindtravel.reduction.app.desktopsuperagent.work.DesktopWorkspaceToolFactory
import com.mindtravel.reduction.app.desktopsuperagent.work.WorkspaceBusinessResources
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTableProtocol
import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.ManagedCardToolProvider
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.CardEffect
import com.mindtravel.reduction.runtime.api.card.cardLifecycleActions
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSourceMounts
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.tool.ToolBinding
import com.mindtravel.reduction.runtime.tool.ToolCatalog
import com.mindtravel.reduction.runtime.tool.ToolMaterials
import com.mindtravel.reduction.runtime.tool.ToolProvider
import com.mindtravel.reduction.runtime.tool.ToolCardSnapshot
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Every workspace binds the one personal card library. Card write power comes from the grant's
 * `edit` effect, never from the workspace name: a workspace without edit cannot mutate the library,
 * and reads stay inside the names its grant allows. The tool is assembled the way production does:
 * ManagedCardToolProvider inside DesktopWorkspaceProviders with a real CardRepository.
 */
class CardWorkspaceGuardTest {
    @get:Rule val temporary = TemporaryFolder()

    private val alpha = "QA/Alpha"
    private val beta = "QA/Beta"
    private val created = "QA/Created"
    private val moved = "QA/Moved"

    private fun platform(root: File): CompanyPlatform = object : CompanyPlatform {
        override val windows = false
        override val configDir = File(root, "config").apply { mkdirs() }
        override fun localPath(path: String) = File(path)
        override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean) = arguments
        override fun gitVerification(root: String, writable: Boolean, config: List<String>) = emptyList<String>()
        override val cardProgramDirectory: File get() = File(root, "program")
        override val cardPageSlicer = object : CardPageSlicer {
            override fun pageCount(file: File) = 1
            override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = if (page == 1) file.readBytes() else null
        }
        override fun python(script: String, useConfiguredReader: Boolean): Process = error("no python in this test")
        override fun copyCardExport(file: File, usePublishedFile: Boolean) = false
        override fun openFolder(folder: File) = Unit
        override fun startLinuxWorkspaceScope(bootstrap: String): Process = error("no shell in this test")
        override fun workspaceSupervisor(): WorkspaceCommandSupervisor = error("no shell in this test")
    }

    private class Fixture(
        val root: File,
        val project: String,
        val grant: WorkspaceGrant,
        val cards: CardRepository,
        val platform: CompanyPlatform,
        writePrefix: String? = null
    ) {
        val settings = object : WorkspaceDirectoryGrants {
            override val agentDirectories = listOf(AgentDirectory(root.path, true, projectId = project))
        }
        private val mounts = object : WorkspaceSourceMounts {
            override fun folderNames() = emptyList<String>()
            override fun resolve(folder: String, relative: String, settings: WorkspaceDirectoryGrants) = File(root, relative)
        }
        val policy = WorkspaceCardPolicy(platform, project, root, { settings }, mounts, emptyList(), { grant }, writePrefix)
        val catalog: ToolCatalog

        init {
            val work = File(root, "work").apply { mkdirs() }
            val state = File(root, "state").apply { mkdirs() }
            val objects = File(state, "materials").apply { mkdirs() }
            val binding = ToolBinding(
                project = project,
                workspace = WorkspaceAccess(root.canonicalPath, true, emptyList()),
                executionDirectory = work,
                stateDirectory = state,
                materials = ToolMaterials(objects, JSONObject()),
                signal = CancelSignal(),
                grants = { grant },
                checkActive = {},
                authorize = { _, _ -> },
                nestedExecutionId = { invocation, ordinal -> invocation.executionId + "/nested/" + ordinal },
                operationId = { invocation, _ -> invocation.executionId },
                freezeCard = { id, card -> ToolCardSnapshot(id, card.title, card.hash, card.cardId) }
            )
            val factory = DesktopWorkspaceToolFactory(platform) { context, tools ->
                tools.register(githubFixture(), "fixture", { WorkspaceToolEffect.REPEATABLE }, { true })
                val card = ManagedCardToolProvider(
                    tools,
                    { CardTool(cards, CardFiles(platform, cards, File(root, "exports")), settings, null, PromptPack, libraryRoot = root) },
                    policy,
                    context::operationId,
                    context::delivered,
                    { _, _ -> },
                    {},
                    PromptPack
                )
                DesktopWorkspaceProviders(card, ToolProvider { emptyList() }, WorkspaceBusinessResources(emptyList())) {}
            }
            catalog = factory.create(binding)
        }

        fun call(arguments: JSONObject): ToolExecution {
            val id = java.util.UUID.randomUUID().toString()
            return catalog.execute(ToolCall("call-$id", "card", arguments.toString()), "exec-$id", "request-$id").execution
        }

        private fun githubFixture() = object : ChatTool {
            override val spec = ToolSpec("github_repository", "fixture", emptyList())
            override fun execute(argumentsJson: String): String {
                val page = JSONObject(argumentsJson).optInt("page", 0)
                return "fixture\n" + JSONObject().put("page", page).put("items", JSONArray()).put("nextPage", JSONObject.NULL)
            }
        }
    }

    private fun cardsFor(root: File): CardRepository {
        val cards = CardRepository(PersonalStore(JdbcLedger(File(root, "personal.sqlite3"))), File(root, "cards"))
        cards.create(alpha, "alpha body")
        cards.create(beta, "beta body")
        cards.attach(beta, "note.txt", "text/plain", ByteArrayInputStream("beta attachment".toByteArray(Charsets.UTF_8)))
        return cards
    }

    private fun fixture(name: String, project: String, grant: WorkspaceGrant, cards: CardRepository, prefix: String? = null): Fixture {
        val root = temporary.newFolder(name)
        return Fixture(root, project, grant, cards, platform(root), prefix)
    }

    private data class CardState(val revision: String, val body: String, val attachments: List<String>)

    private fun snapshot(cards: CardRepository): Map<String, CardState> =
        cards.list().associate { info ->
            val card = requireNotNull(cards.resolve(info.id)) { "card disappeared while snapshotting" }
            info.name to CardState(cards.lifecycleRevision(card.id.value), card.document,
                card.attachments.map { it.id.value + ":" + it.filename + ":" + it.content.value })
        }

    private fun revision(cards: CardRepository, name: String) = cards.lifecycleRevision(name)

    private fun mutatingActions(): List<CardAction> = CardAction.entries.filter { it.effect == CardEffect.EDIT }

    /** Arguments the workspace card tool can decode; edit arguments are refused before they are executed. */
    private fun argumentsFor(action: CardAction, cards: CardRepository): JSONObject {
        val op = when (action) {
            CardAction.CARD_MOVE -> JSONObject().put("action", "card.move").put("to", moved)
                .put("revision", revision(cards, alpha))
            CardAction.CARD_DELETE -> JSONObject().put("action", "card.delete").put("revision", revision(cards, alpha))
            CardAction.CARD_RESTORE -> JSONObject().put("action", "card.restore").put("trashId", "missing-trash")
            else -> if ('.' in action.field) JSONObject().put("action", action.field)
            else JSONObject().put(action.field, if (action == CardAction.CREATE) "draft body" else true)
        }
        val target = when (action) {
            CardAction.CREATE -> created
            CardAction.CARD_MOVE -> alpha
            else -> alpha
        }
        return JSONObject().put("card", target).put("do", op)
    }

    @Test fun everyMutatingActionIsRefusedWithoutEditAndLeavesTheLibraryUnchanged() {
        val actions = mutatingActions()
        // The enumeration is derived from the dispatch table, not a hand-written list.
        val lifecycle = cardLifecycleActions.map { field -> actions.single { it.field == field } }
        assertTrue("cardLifecycleActions must be covered: " + lifecycle.map { it.field }, actions.containsAll(lifecycle))
        val tableMutations = CardTableProtocol.actions.mapNotNull { field -> actions.find { it.field == field } }
        assertTrue("CardTableProtocol mutations must be covered: " + tableMutations.map { it.field },
            tableMutations.isNotEmpty() && actions.containsAll(tableMutations))

        val cards = cardsFor(temporary.newFolder("no-edit-library"))
        val grant = WorkspaceGrant(card = setOf("read", "deliver", "export"),
            cardNames = setOf(alpha, beta, created, moved))
        val fixture = fixture("no-edit", "research", grant, cards)
        val before = snapshot(cards)

        for (action in actions) {
            val result = fixture.call(argumentsFor(action, cards))
            // The legacy single-action rename/delete are refused in favour of card.move/card.delete.
            val expected = if (action in setOf(CardAction.RENAME, CardAction.DELETE)) "invalid_arguments" else "permission"
            assertEquals("${action.field} was not refused without edit: ${result.text}", expected, result.errorCode)
            assertEquals("${action.field} changed the personal library", before, snapshot(cards))
        }
    }

    @Test fun aDifferentlyNamedWorkspaceWithEditCanWriteACard() {
        val cards = cardsFor(temporary.newFolder("other-edit-library"))
        val grant = WorkspaceGrant(card = setOf("read", "edit", "deliver"), cardNames = setOf(created))
        val fixture = fixture("other-edit", "research", grant, cards)

        val create = fixture.call(JSONObject().put("card", created).put("do", JSONObject().put("create", "created by research")))
        assertEquals(create.text, ToolExecution.Status.SUCCEEDED, create.status)
        assertTrue(cards.findCards(created).isNotEmpty())
    }

    @Test fun aWorkspaceNamedPersonalWithoutEditCannotWriteACard() {
        val cards = cardsFor(temporary.newFolder("personal-no-edit-library"))
        val before = snapshot(cards)
        val grant = WorkspaceGrant(personal = true, card = setOf("read", "deliver"), cardNames = setOf(created))
        val fixture = fixture("personal-no-edit", "personal", grant, cards)

        val create = fixture.call(JSONObject().put("card", created).put("do", JSONObject().put("create", "not allowed")))
        assertEquals(create.text, "permission", create.errorCode)
        assertEquals(before, snapshot(cards))
    }

    @Test fun theSameGrantWithProjectPersonalPassesTheSameCallsAndRealWritesCommit() {
        val actions = mutatingActions()
        val grant = WorkspaceGrant(card = setOf("read", "edit", "deliver", "export"),
            cardNames = setOf(alpha, beta, created, moved))
        for (action in actions) {
            val suffix = action.field.replace('.', '-')
            val cards = cardsFor(temporary.newFolder("personal-lib-" + suffix))
            val personal = fixture("personal-ws-" + suffix, "personal", grant, cards)
            val result = personal.call(argumentsFor(action, cards))
            assertNotEquals("${action.field} was refused in personal by the role guard: ${result.text}", "permission", result.errorCode)
        }

        val cards = cardsFor(temporary.newFolder("personal-writes-lib"))
        val personal = fixture("personal-writes-ws", "personal", grant, cards)
        val create = personal.call(JSONObject().put("card", created).put("do", JSONObject().put("create", "created body")))
        assertEquals(create.text, ToolExecution.Status.SUCCEEDED, create.status)
        assertTrue(cards.findCards(created).isNotEmpty())

        val source = JSONObject(personal.call(JSONObject().put("card", created)
            .put("do", JSONObject().put("source", true))).text)
        val replace = personal.call(JSONObject().put("card", created).put("do", JSONObject().put("replace", "replaced body")
            .put("revision", source.getString("revision"))))
        assertEquals(replace.text, ToolExecution.Status.SUCCEEDED, replace.status)
        assertTrue(requireNotNull(cards.resolve(created)).document.contains("replaced body"))

        val move = personal.call(JSONObject().put("card", created).put("do", JSONObject().put("action", "card.move")
            .put("to", moved).put("revision", revision(cards, created))))
        assertEquals(move.text, ToolExecution.Status.SUCCEEDED, move.status)
        assertEquals(moved, cards.pathOf(moved))

        val delete = personal.call(JSONObject().put("card", moved).put("do", JSONObject().put("action", "card.delete")
            .put("revision", revision(cards, moved))))
        assertEquals(delete.text, ToolExecution.Status.SUCCEEDED, delete.status)
        val trashId = JSONArray(cards.trashListJson()).getJSONObject(0).getString("trashId")
        val restore = personal.call(JSONObject().put("card", moved).put("do", JSONObject().put("action", "card.restore")
            .put("trashId", trashId)))
        assertEquals(restore.text, ToolExecution.Status.SUCCEEDED, restore.status)
        assertEquals(moved, cards.pathOf(moved))
    }

    @Test fun deliverDoesNotChangeTheLibrary() {
        val cards = cardsFor(temporary.newFolder("deliver-library"))
        val before = snapshot(cards)
        val grant = WorkspaceGrant(card = setOf("read", "deliver"), cardNames = setOf(alpha))
        val fixture = fixture("deliver", "research", grant, cards)

        val deliver = fixture.call(JSONObject().put("card", alpha).put("do", JSONObject().put("deliver", true)))
        assertEquals(deliver.text, ToolExecution.Status.SUCCEEDED, deliver.status)
        assertEquals(before, snapshot(cards))
    }

    /** A workspace added a minute ago has no card grant at all, so the card tool is disabled again. */
    @Test fun aWorkspaceWithoutAnyCardGrantHasItsCardToolDisabled() {
        val cards = cardsFor(temporary.newFolder("ungranted-library"))
        val before = snapshot(cards)
        val fixture = fixture("ungranted", "research", WorkspaceGrant(), cards)

        assertFalse(fixture.policy.enabled())
        val read = fixture.call(JSONObject().put("card", alpha).put("do", JSONObject().put("source", true)))
        assertEquals(read.text, ToolExecution.Status.FAILED, read.status)
        assertEquals("permission", read.errorCode)
        assertEquals(before, snapshot(cards))

        val denied = fixture("card-denied", "research", WorkspaceGrant(denyTools = setOf("card")), cards)
        val refused = denied.call(JSONObject().put("card", alpha).put("do", JSONObject().put("source", true)))
        assertEquals(refused.text, ToolExecution.Status.FAILED, refused.status)
        assertEquals("permission", refused.errorCode)
    }

    @Test fun nonPersonalReadsStayInsideItsNamedGrant() {
        val cards = cardsFor(temporary.newFolder("reads-library"))
        val named = fixture("reads-named", "research", WorkspaceGrant(card = setOf("read"), cardNames = setOf(alpha)), cards)

        val read = named.call(JSONObject().put("card", alpha).put("do", JSONObject().put("source", true)))
        assertEquals(read.text, ToolExecution.Status.SUCCEEDED, read.status)
        assertTrue(JSONObject(read.text).getString("source").contains("alpha body"))

        val other = named.call(JSONObject().put("card", beta).put("do", JSONObject().put("source", true)))
        assertEquals(other.text, "permission", other.errorCode)
        val list = named.call(JSONObject().put("do", JSONObject().put("list", true)))
        assertEquals(list.text, "permission", list.errorCode)
    }

    @Test fun aGrantWithoutCardNamesIsUnrestrictedAndAnEmptySetReadsNothing() {
        val cards = cardsFor(temporary.newFolder("reads-none-library"))
        val unrestricted = fixture("null-names", "research", WorkspaceGrant(card = setOf("read")), cards)
        val read = unrestricted.call(JSONObject().put("card", beta).put("do", JSONObject().put("source", true)))
        assertEquals(read.text, ToolExecution.Status.SUCCEEDED, read.status)
        val list = unrestricted.call(JSONObject().put("do", JSONObject().put("list", true)))
        assertEquals(list.text, ToolExecution.Status.SUCCEEDED, list.status)

        val empty = fixture("empty-names", "research", WorkspaceGrant(card = setOf("read"), cardNames = emptySet()), cards)
        val deniedRead = empty.call(JSONObject().put("card", alpha).put("do", JSONObject().put("source", true)))
        assertEquals("empty-names read a card without a named grant: ${deniedRead.text}", "permission", deniedRead.errorCode)
        val deniedList = empty.call(JSONObject().put("do", JSONObject().put("list", true)))
        assertEquals("empty-names listed the library without a named grant: ${deniedList.text}", "permission", deniedList.errorCode)
    }

    @Test fun aFolderPrefixRefusesEveryMutatingActionOutsideIt() {
        val cards = cardsFor(temporary.newFolder("prefix-outside-library"))
        val grant = WorkspaceGrant(card = setOf("read", "edit", "deliver", "export"),
            cardNames = setOf(alpha, beta, created, moved))
        val fixture = fixture("prefix-outside", "research", grant, cards, prefix = "Other")
        val before = snapshot(cards)

        for (action in mutatingActions().filter { it != CardAction.CARD_RESTORE }) {
            val result = fixture.call(argumentsFor(action, cards))
            val expected = if (action in setOf(CardAction.RENAME, CardAction.DELETE)) "invalid_arguments" else "permission"
            assertEquals("${action.field} was not refused outside the folder prefix: ${result.text}", expected, result.errorCode)
            assertEquals("${action.field} changed the library outside the folder prefix", before, snapshot(cards))
        }
    }

    @Test fun everyWriteInsideTheFolderPrefixStillCommits() {
        val cards = cardsFor(temporary.newFolder("prefix-inside-library"))
        val grant = WorkspaceGrant(card = setOf("read", "edit", "deliver", "export"),
            cardNames = setOf(alpha, created, moved))
        val fixture = fixture("prefix-inside", "research", grant, cards, prefix = "QA")

        val create = fixture.call(JSONObject().put("card", created).put("do", JSONObject().put("create", "created inside")))
        assertEquals(create.text, ToolExecution.Status.SUCCEEDED, create.status)
        assertTrue(cards.findCards(created).isNotEmpty())

        val source = JSONObject(fixture.call(JSONObject().put("card", created)
            .put("do", JSONObject().put("source", true))).text)
        val replace = fixture.call(JSONObject().put("card", created).put("do", JSONObject().put("replace", "replaced inside")
            .put("revision", source.getString("revision"))))
        assertEquals(replace.text, ToolExecution.Status.SUCCEEDED, replace.status)

        val move = fixture.call(JSONObject().put("card", created).put("do", JSONObject().put("action", "card.move")
            .put("to", moved).put("revision", revision(cards, created))))
        assertEquals(move.text, ToolExecution.Status.SUCCEEDED, move.status)
        assertEquals(moved, cards.pathOf(moved))

        val delete = fixture.call(JSONObject().put("card", moved).put("do", JSONObject().put("action", "card.delete")
            .put("revision", revision(cards, moved))))
        assertEquals(delete.text, ToolExecution.Status.SUCCEEDED, delete.status)
        val trashId = JSONArray(cards.trashListJson()).getJSONObject(0).getString("trashId")
        val restore = fixture.call(JSONObject().put("card", moved).put("do", JSONObject().put("action", "card.restore")
            .put("trashId", trashId)))
        assertEquals(restore.text, ToolExecution.Status.SUCCEEDED, restore.status)
        assertEquals(moved, cards.pathOf(moved))
    }

    @Test fun aMoveIsRefusedWhenEitherSideLeavesTheFolderPrefix() {
        val cards = cardsFor(temporary.newFolder("prefix-move-library"))
        cards.create("Other/Card", "other body")
        val grant = WorkspaceGrant(card = setOf("read", "edit", "deliver"),
            cardNames = setOf(alpha, "Other/Card", moved))
        val fixture = fixture("prefix-move", "research", grant, cards, prefix = "QA")
        val before = snapshot(cards)

        val sourceInside = fixture.call(JSONObject().put("card", alpha).put("do", JSONObject().put("action", "card.move")
            .put("to", "Other/Moved").put("revision", revision(cards, alpha))))
        assertEquals(sourceInside.text, "permission", sourceInside.errorCode)

        val sourceOutside = fixture.call(JSONObject().put("card", "Other/Card").put("do", JSONObject().put("action", "card.move")
            .put("to", moved).put("revision", revision(cards, "Other/Card"))))
        assertEquals(sourceOutside.text, "permission", sourceOutside.errorCode)

        assertEquals(before, snapshot(cards))
    }

    @Test fun aNamePrefixIsNotAFolderBoundaryForRealWrites() {
        val cards = cardsFor(temporary.newFolder("prefix-boundary-library"))
        val grant = WorkspaceGrant(card = setOf("read", "edit", "deliver"))
        val fixture = fixture("prefix-boundary", "research", grant, cards, prefix = "工作")

        val siblingName = fixture.call(JSONObject().put("card", "工作区/x").put("do", JSONObject().put("create", "sibling")))
        assertEquals(siblingName.text, "permission", siblingName.errorCode)
        assertTrue(cards.findCards("工作区/x").isEmpty())

        val inside = fixture.call(JSONObject().put("card", "工作/x").put("do", JSONObject().put("create", "inside")))
        assertEquals(inside.text, ToolExecution.Status.SUCCEEDED, inside.status)
        assertTrue(cards.findCards("工作/x").isNotEmpty())

        // Reads outside the prefix still work.
        val read = fixture.call(JSONObject().put("card", alpha).put("do", JSONObject().put("source", true)))
        assertEquals(read.text, ToolExecution.Status.SUCCEEDED, read.status)
        assertTrue(JSONObject(read.text).getString("source").contains("alpha body"))
    }

    @Test fun aRestoreDestinationOutsideThePrefixIsRefused() {
        val cards = cardsFor(temporary.newFolder("prefix-restore-library"))
        val grant = WorkspaceGrant(card = setOf("read", "edit", "deliver"))
        val fixture = fixture("prefix-restore", "research", grant, cards, prefix = "QA")
        val delete = fixture.call(JSONObject().put("card", alpha).put("do", JSONObject().put("action", "card.delete")
            .put("revision", revision(cards, alpha))))
        assertEquals(delete.text, ToolExecution.Status.SUCCEEDED, delete.status)
        val trashId = JSONArray(cards.trashListJson()).getJSONObject(0).getString("trashId")

        val outside = fixture.call(JSONObject().put("card", alpha).put("do", JSONObject().put("action", "card.restore")
            .put("trashId", trashId).put("to", "Other/Alpha")))
        assertEquals(outside.text, "permission", outside.errorCode)
        assertTrue(cards.findCards("Other/Alpha").isEmpty())
    }
}
