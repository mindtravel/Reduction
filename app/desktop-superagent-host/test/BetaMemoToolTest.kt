package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceToolFactory
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.plugin.standard.tasks.storage.Repeat
import com.mindtravel.reduction.plugin.standard.tasks.tools.MemoTool
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.tool.ToolBinding
import com.mindtravel.reduction.runtime.tool.ToolCardSnapshot
import com.mindtravel.reduction.runtime.tool.ToolCatalog
import com.mindtravel.reduction.runtime.tool.ToolMaterials
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The beta worker's `todo` tool is the desk's one MemoStore, so a ticket's write lands where the
 * program card reads from. A host that keeps no to-dos never declares it. The master never sees it.
 */
class BetaMemoToolTest {
    @get:Rule val folder = TemporaryFolder()

    private class RecordingSink : EventSink {
        private val seen = mutableListOf<NativeEvent>()
        override fun emit(event: NativeEvent) { seen += event }
        fun memosChanged() = seen.count { it is NativeEvent.MemosChanged }
    }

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

    private fun catalog(root: File, personal: PersonalStore, memoTool: ChatTool?): ToolCatalog {
        val platform = platform(root)
        val settings = AppSettings(agentDirectories = listOf(AgentDirectory(root.absolutePath, true, projectId = "personal")))
        val cards = CardRepository(personal, File(root, "cache"))
        val state = File(root, "state").apply { mkdirs() }
        val execution = File(root, "work").apply { mkdirs() }
        val grant = WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver"))
        val factory = workspaceToolFactory(platform, { settings }, cards,
            CardFiles(platform, cards, File(root, "exports")), CardSources(File(root, "mounts.json")),
            memoTool = memoTool) { _, _ -> }
        return factory.create(ToolBinding(
            project = "personal",
            workspace = requireNotNull(WorkspaceAccess.read("personal", settings, platform::localPath)),
            executionDirectory = execution,
            stateDirectory = state,
            materials = ToolMaterials(File(state, "objects").apply { mkdirs() }, JSONObject()),
            signal = CancelSignal(),
            grants = { grant },
            checkActive = {},
            authorize = { _, _ -> },
            nestedExecutionId = { parent, ordinal -> parent.executionId + "/nested/" + ordinal },
            operationId = { invocation, _ -> invocation.executionId },
            freezeCard = { id, card -> ToolCardSnapshot(id, card.title, card.hash, card.cardId) },
            protectedRoots = listOf(state),
        ))
    }

    private fun call(catalog: ToolCatalog, arguments: String, ordinal: Int) =
        catalog.execute(ToolCall("call-$ordinal", "todo", arguments), "exec-$ordinal", "request-$ordinal").execution

    private fun personal(root: File) = PersonalStore(JdbcLedger(File(root, "personal.sqlite3")))

    @Test fun aWorkerAddWritesTheSharedStoreAndNotifiesOnceAndListReadsItBack() {
        val root = folder.newFolder("add")
        val library = personal(root)
        val store = MemoStore(library)
        val sink = RecordingSink()
        val catalog = catalog(root, library, MemoTool(store, sink))

        assertTrue(catalog.specs().any { it.name == "todo" })

        val added = call(catalog, """{"action":"add","text":"HIAS 讲座","date":"2026-12-16"}""", 1)
        assertEquals(added.text, ToolExecution.Status.SUCCEEDED, added.status)
        assertEquals("HIAS 讲座", store.all().single().text)
        assertEquals(1, sink.memosChanged())

        val listed = call(catalog, """{"action":"list"}""", 2)
        assertEquals(listed.text, ToolExecution.Status.SUCCEEDED, listed.status)
        assertTrue(listed.text, listed.text.contains("HIAS 讲座"))
        assertEquals("list must not refresh the program card", 1, sink.memosChanged())
    }

    @Test fun aRepeatingTodoStillUsesTheExistingMemoStoreRules() {
        val root = folder.newFolder("repeat")
        val library = personal(root)
        val store = MemoStore(library)
        val catalog = catalog(root, library, MemoTool(store, RecordingSink()))

        val added = call(catalog, """{"action":"add","text":"喂猫","repeat":"每天"}""", 1)
        assertEquals(added.text, ToolExecution.Status.SUCCEEDED, added.status)
        val memo = store.all().single()
        assertEquals(Repeat.DAILY, memo.repeat)
        assertEquals(store.today(), memo.due)

        val ticked = call(catalog, """{"action":"done","id":"${memo.id}"}""", 2)
        assertEquals(ticked.text, ToolExecution.Status.SUCCEEDED, ticked.status)
        val next = store.find(memo.id)!!
        assertEquals(Repeat.DAILY, next.repeat)
        assertEquals(store.today().plusDays(1), next.due)
        assertFalse(next.done)
    }

    @Test fun aHostWithoutMemosDoesNotDeclareTodoAndCallsFailGracefully() {
        val root = folder.newFolder("no-memos")
        val catalog = catalog(root, personal(root), null)

        assertFalse(catalog.specs().any { it.name == "todo" })
        val called = call(catalog, """{"action":"list"}""", 1)
        assertEquals(ToolExecution.Status.FAILED, called.status)
    }

    @Test fun todoWritesAskForAReceiptAndListingIsRepeatable() {
        val root = folder.newFolder("effects")
        val library = personal(root)
        val store = MemoStore(library)
        val catalog = catalog(root, library, MemoTool(store, RecordingSink()))

        assertTrue(catalog.effect("todo", JSONObject().put("action", "add")).needsReconciliation)
        assertTrue(catalog.effect("todo", JSONObject().put("action", "done")).needsReconciliation)
        assertFalse(catalog.effect("todo", JSONObject().put("action", "list")).needsReconciliation)
    }
}
