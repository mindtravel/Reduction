package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.app.desktopsuperagent.work.workspaceCommandRunner

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.app.desktopcommon.host.ConversationAssembly
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandFailed

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandMount

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.path
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository

import com.mindtravel.reduction.runtime.model.DiagnosticChatGateway

import com.mindtravel.reduction.app.desktophost.host.Desktop
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPersonalWorkspace
import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopSuperAgent
import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.app.desktopsuperagent.host.desktopSuperAgentHarness
import com.mindtravel.reduction.app.desktophost.installDesktopShutdown

import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy



import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig

import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentConversationDelivery
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentWorkspaceCommands
import com.mindtravel.reduction.app.desktopsuperagent.superagent.RequestAttachments

import com.mindtravel.reduction.runtime.api.CancelSignal

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.api.workflow.TaskHarnessOwner
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput

import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.plugin.model.support.CompletionsGateway
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantTools
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.*
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.net.URLClassLoader
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

class SuperAgentDesktopEntryTest {
    @get:Rule val temporary = object : TemporaryFolder() {
        override fun after() {
            try {
                System.getProperty("desktopSuperAgentTraceDirectory")?.let { output ->
                    root.walkTopDown().filter { file ->
                        file.isFile && (file.extension == "jsonl" ||
                            file.relativeTo(root).toPath().any { it.toString() == "diagnostics" })
                    }
                        .forEach { it.copyTo(File(output, it.relativeTo(root).path), overwrite = true) }
                }
            } finally {
                super.after()
            }
        }
    }
    private val policyField = WorkflowPolicy::class.java.getDeclaredField("installed").apply { isAccessible = true }
    private var originalPolicy: Any? = null
    @Before fun installIsolatedPolicy() {
        originalPolicy = policyField.get(null)
        WorkflowPolicy.useConfig(temporary.newFolder("policy"))
    }
    @After fun restorePolicy() { policyField.set(null, originalPolicy) }

    @Test fun releaseTrialResearchesOrcaInsideTheKnowledgeWorkspace() {
        Fixture(temporary.newFolder(), orcaTrial = true).use { h ->
            val source = File(h.workspace, "orca-project.md")
            val facts = "Orca release fixture: a workflow connects tasks, inputs and outputs.\n"
            source.writeText(facts)
            java.io.RandomAccessFile(File(h.workspace, "large-reference.bin"), "rw").use {
                it.setLength(128L * 1024 * 1024)
            }
            File(h.workspace, ".env").writeText("fixture-private")
            h.configureWorkers()
            val goal = "@Knowledge 调查 Orca 这个 AI workflow 项目"
            assertTrue(h.conversation.submit(goal))
            h.await {
                h.owner.wake()
                facts in h.savedResults()
            }
            val result = h.data.walkTopDown().single { it.name == "orca-research.md" }
            assertEquals(facts, result.readText())
            assertEquals(facts, source.readText())
            assertFalse(File(h.workspace, result.name).exists())
            assertFalse(File(h.workspace, ".git").exists())
            val ticketHead = File(result.parentFile, ".git/HEAD").readText()
            assertTrue(ticketHead.startsWith("ref: refs/heads/"))
            val view = h.owner.read("Knowledge")
            assertEquals(Fixture.SOURCE_BRIEF, view.getJSONArray("triggers").getJSONObject(0).getString("preview"))
            assertFalse(view.getJSONArray("triggers").getJSONObject(0).getString("preview").contains(goal))
            assertEquals("completed", view.getJSONArray("tickets").getJSONObject(0).getString("state"))
            assertEquals(0, h.owner.read("personal").getJSONArray("triggers").length())
            val events = h.shellFailures().objects()
            val ready = events.single { it.getString("type") == "shell.sandbox.ready" }.getJSONObject("evidence")
            val exited = events.single { it.getString("type") == "shell.exited" }.getJSONObject("evidence")
            assertTrue(exited.getBoolean("processTreeExited"))
            assertEquals(ready.getLong("pid"), exited.getLong("pid"))
            h.snapshot("orca-release-trial", JSONObject().put("goal", goal).put("brief", Fixture.SOURCE_BRIEF).put("view", view)
                .put("source", facts).put("artifact", result.readText()).put("ready", ready).put("exit", exited)
                .put("sourceGit", File(h.workspace, ".git").exists()).put("ticketHead", ticketHead)
                .put("conversation", JSONArray(h.savedResults())))
        }
    }

    @Test fun harnessVerifiesExistingGitAndInitializesOnlyAuthorizedDirectories() {
        assumeTrue("needs Git for Windows", DesktopRuntime.company.gitAvailable)
        val workspace = temporary.newFolder("project").canonicalFile
        val ticket = temporary.newFolder("ticket").canonicalFile
        File(workspace, "original.txt").writeText("untouched")
        val pool = Executors.newSingleThreadExecutor()
        val signal = CancelSignal()
        val receipts = mutableListOf<WorkspaceCommandResult>()
        val commands = SuperAgentWorkspaceCommands(pool, {
            WorkspaceCommandAccess(listOf(WorkspaceCommandMount(workspace, true), WorkspaceCommandMount(ticket, true)),
                emptyList(), checkCurrent = signal::ensureActive)
        }, receipts::add, platform = DesktopRuntime.company, runner = workspaceCommandRunner(DesktopRuntime.company), workspaceRoot = workspace)
        fun verify() = commands.verifyDirectory(ticket.path, signal).toCompletableFuture().get(15, TimeUnit.SECONDS)
        fun run(directory: File, command: String) =
            commands.run(command, directory.path, emptyMap(), signal).toCompletableFuture().get(15, TimeUnit.SECONDS)
        try {
            verify()
            val initialized = JSONObject()
                .put("workspaceHead", File(workspace, ".git/HEAD").readText())
                .put("ticketHead", File(ticket, ".git/HEAD").readText())
                .put("staged", File(workspace, ".git/index").exists())
                .put("original", File(workspace, "original.txt").readText())
                .put("exit", receipts.last().exitCode).put("treeExited", receipts.last().processTreeExited)

            // Prepare the Git fixtures with shell builtins. Windows AppContainer can
            // reject a child launched by BusyBox, while verification launches Git directly.
            run(workspace, "printf '%s\\n' 'ref: refs/heads/existing' > .git/HEAD")
            run(ticket, "printf '%s\\n' 'ref: refs/heads/prepared-ticket' > .git/HEAD")
            verify()
            val sources = WorkspaceSourcePages(workspace, { it }, signal::ensureActive)
            val visibleNames = sources.page(WorkspaceSourcePages.ROOT, 0).getJSONArray("entries")
                .objects().map { it.getString("name") }
            assertEquals(listOf("original.txt"), visibleNames)
            val blockedPaths = sources.shellExclusions { true }.objects().map { it.getString("path") }
            assertEquals(listOf(".git"), blockedPaths)
            val preserved = JSONObject().put("workspaceHead", File(workspace, ".git/HEAD").readText())
                .put("ticketHead", File(ticket, ".git/HEAD").readText()).put("exit", receipts.last().exitCode)
                .put("visibleNames", JSONArray(visibleNames)).put("blockedPaths", JSONArray(blockedPaths))

            val gitFile = File(workspace, ".git")
            Files.move(gitFile.toPath(), File(workspace, "git-data").toPath())
            run(workspace, "printf '%s\\n' 'gitdir: git-data' > .git")
            val linkedBefore = gitFile.readText()
            verify()
            val linked = JSONObject().put("before", linkedBefore).put("after", gitFile.readText())
                .put("exit", receipts.last().exitCode)

            gitFile.writeText("invalid gitfile")
            assertTrue(assertThrows(ExecutionException::class.java) { verify() }.cause is WorkspaceCommandFailed)
            val invalidRoot = JSONObject().put("exit", receipts.last().exitCode)
                .put("marker", gitFile.readText()).put("error", receipts.last().stderr)
            gitFile.writeText(linkedBefore)

            run(ticket, "printf '\\n%s\\n' '[credential]' 'helper = fixture-local' >> .git/config")
            val refusal = assertThrows(ExecutionException::class.java) { verify() }.cause
            val invalidTicket = JSONObject().put("exit", receipts.last().exitCode)
                .put("head", File(ticket, ".git/HEAD").readText()).put("error", refusal?.message)
            assertTrue(initialized.getString("workspaceHead").startsWith("ref: refs/heads/"))
            assertTrue(initialized.getString("ticketHead").startsWith("ref: refs/heads/"))
            assertFalse(initialized.getBoolean("staged"))
            assertEquals("untouched", initialized.getString("original"))
            assertEquals("ref: refs/heads/existing", preserved.getString("workspaceHead").trim())
            assertEquals("ref: refs/heads/prepared-ticket", preserved.getString("ticketHead").trim())
            assertEquals(linkedBefore, linked.getString("after"))
            assertTrue(linkedBefore.startsWith("gitdir: "))
            assertEquals("invalid gitfile", invalidRoot.getString("marker"))
            assertTrue(invalidTicket.getString("error").contains("credential.helper"))
            System.getProperty("desktopSuperAgentEvidence")?.let { out ->
                File(out).mkdirs()
                File(out, "workspace-git.json").writeText(JSONObject()
                    .put("initialized", initialized).put("preserved", preserved).put("linked", linked)
                    .put("invalidRoot", invalidRoot).put("invalidTicket", invalidTicket).toString(2))
            }
        } finally {
            signal.cancel()
            pool.shutdown()
            check(pool.awaitTermination(15, TimeUnit.SECONDS))
        }
    }

    /** WD02: one workspace sends work with attachments to personal, which reads them and writes the card. */
    @Test fun aWorkspaceSendsWorkWithAttachmentsToPersonalWhichWritesTheCard() {
        Fixture(temporary.newFolder(), dispatchTask = true).use { h ->
            h.configureWorkers()
            assertTrue(h.conversation.submit("把这里的资料汇总成一张卡片。", "", emptyList(), trace = "workspace-dispatch"))
            h.await { h.owner.read("demo").getJSONArray("tickets").let { it.length() == 1 && it.getJSONObject(0).getString("state") == "completed" } }
            // WD02: the sender gets the ordinary receipt; the attachment identity travels with it.
            val receipt = JSONObject(h.dispatchResults.single { it.startsWith("demo: ") }.removePrefix("demo: "))
            assertEquals("stored", receipt.getString("received"))
            val attachment = receipt.getJSONArray("attachments").getJSONObject(0)
            assertEquals("交接验收.txt", attachment.getString("name"))
            assertEquals(MessageDigest.getInstance("SHA-256").digest("dispatch-proof 正文".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }, attachment.getString("sha256"))
            h.await(60) { h.owner.read("personal").getJSONArray("tickets").length() == 1 }
            val done = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            fun ticket() = h.owner.read("personal").getJSONArray("tickets").getJSONObject(0)
            while (System.nanoTime() < done && ticket().getString("state") !in setOf("completed", "failed")) Thread.sleep(100)
            assertEquals("personal ticket " + ticket() + " results=" + h.dispatchResults, "completed", ticket().getString("state"))
            val written = PersonalStore(JdbcLedger(File(h.data, "personal.sqlite3"))).cards()
            assertEquals("cards=" + written.map { it.folder + "|" + it.title } + " results=" + h.dispatchResults, 1, written.size)
            assertTrue(written.single().document.contains("dispatch-proof 正文"))
            // Both workspaces report into the one conversation the original request came from.
            assertTrue(h.savedResults().toString(), h.savedResults().any { it.contains("资料已交给 personal") })
            h.await { h.savedResults().any { it.contains("卡片已写成") } }
        }
    }

    /** BF07: the assistant reads a worker's delivered file and hands its reference on to personal. */
    @Test fun assistantHandsOnAFileAnotherWorkspaceDelivered() = runDeliverableHandover(largeBinary = false)

    /** BF07 and DV11: a several-megabyte binary attachment travels the same way, byte for byte. */
    @Test fun assistantHandsOnASeveralMegabyteBinaryAttachment() = runDeliverableHandover(largeBinary = true)

    private fun runDeliverableHandover(largeBinary: Boolean) {
        val file = if (largeBinary) "handoff.bin" else Fixture.DH_FILE
        val text = if (largeBinary) null else Fixture.DH_TEXT
        val bytes = if (largeBinary) ByteArray(3 * 1024 * 1024) else Fixture.DH_TEXT.toByteArray(Charsets.UTF_8)
        val sha = if (largeBinary) Fixture.DH_LARGE_SHA256 else Fixture.DH_SHA256
        Fixture(temporary.newFolder(), deliverableHandover = true, largeBinaryAttachment = largeBinary).use { h ->
            h.configureWorkers()
            assertTrue(h.conversation.submit(Fixture.DH_SEED))
            h.await(60) { h.owner.read("demo").getJSONArray("tickets").optJSONObject(0)?.optString("state") == "completed" }
            val demo=h.owner.read("demo").getJSONArray("tickets").getJSONObject(0)
            val demoId=demo.getString("ticket_id")
            val listed=h.owner.read("demo", "ticket/$demoId/result", 0).getJSONArray("deliverables")
            assertEquals(1, listed.length())
            val item=listed.getJSONObject(0)
            assertEquals(if (largeBinary) "attachment" else "file", item.getString("kind"))
            assertEquals(file, item.getString("name"))
            assertEquals(bytes.size.toLong(), item.getLong("size"))
            assertEquals(sha, item.getString("sha256"))
            val reference=item.getJSONObject("reference")
            assertEquals("superagent", reference.getString("harnessId"))
            assertEquals("ticket/$demoId/deliverable/1", reference.getString("resource"))

            assertTrue(h.conversation.submit(Fixture.DH_HANDOVER))
            val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(60)
            fun personal(): JSONObject? = runCatching { h.owner.read("personal").getJSONArray("tickets").getJSONObject(0) }.getOrNull()
            while(System.nanoTime()<until && personal()?.optString("state") !in setOf("completed","failed")) Thread.sleep(100)
            assertEquals("personal ticket " + personal() + " results=" + h.dispatchResults, "completed", personal()!!.getString("state"))
            assertTrue("personal did not read the delivered bytes: " + h.dispatchResults,
                h.dispatchResults.any { it.contains(sha) && (text == null || it.contains(text)) })

            val origin=h.store.messages().single { it.role=="user" && it.content==Fixture.DH_HANDOVER }
            val dispatch=h.history.dispatchOrigin(origin.id.value, origin.at)
            val frozen=RequestAttachments(File(h.data, "request-attachments"))
                .find(requireNotNull(dispatch.libraryId), dispatch.messageId, "personal")
            assertEquals("the hand-over freezes exactly one file", 1, frozen.size)
            assertEquals(sha, frozen.single().sha256)
            assertArrayEquals(bytes,
                File(File(File(h.data, "request-attachments"), "objects"), frozen.single().sha256).readBytes())
            h.snapshot("deliverable-handover", JSONObject().put("demo", demo).put("deliverables", listed)
                .put("personal", personal()).put("frozen", frozen.single().sha256)
                .put("dispatch", JSONArray(h.dispatchResults)))
        }
    }

    /** BF08: a deliverable whose workspace is no longer readable is refused before anything is sent. */
    @Test fun refusesADeliveredFileWhenItsWorkspaceIsNoLongerReadable() {
        Fixture(temporary.newFolder(), deliverableHandover = true).use { h ->
            val reference = reportedFile(h)
            synchronized(h.lock) {
                h.settings = h.settings.copy(agentDirectories = h.settings.agentDirectories.filter { it.projectId != "demo" })
                h.owner.refresh()
            }
            val failure = assertThrows(ToolProblem::class.java) { handOver(h, reference) }
            assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains("读不到"))
            assertEquals(0, h.owner.read("personal").getJSONArray("triggers").length())
        }
    }

    /** BF09: a delivered file that has gone, or changed since the report, is refused with the reason. */
    @Test fun refusesADeliveredFileThatHasGoneOrChanged() {
        Fixture(temporary.newFolder(), deliverableHandover = true).use { h ->
            val reference = reportedFile(h)
            val file = File(h.workspace, Fixture.DH_FILE)
            assertTrue(file.delete())
            val missing = assertThrows(ToolProblem::class.java) { handOver(h, reference) }
            assertTrue(missing.message.orEmpty(), missing.message.orEmpty().contains("不在"))
            assertEquals(0, h.owner.read("personal").getJSONArray("triggers").length())

            file.writeText("changed after the report")
            val changed = assertThrows(ToolProblem::class.java) { handOver(h, reference) }
            assertTrue(changed.message.orEmpty(), changed.message.orEmpty().contains("变了"))
            assertEquals(0, h.owner.read("personal").getJSONArray("triggers").length())
        }
    }

    /** BF10: a delivered card has a name and kind only; it travels in the brief, not as a file. */
    @Test fun aDeliveredCardHasNoFileReference() {
        Fixture(temporary.newFolder(), personalCardTask = true).use { h ->
            h.configureWorkers()
            assertTrue(h.conversation.submit("请在个人库创建一张名为默认工作区验收的卡片。"))
            h.await { h.savedResults().any { it.contains("个人卡片已保存") } }
            val ticket=h.owner.read("personal").getJSONArray("tickets").getJSONObject(0)
            val listed=h.owner.read("personal", "ticket/${ticket.getString("ticket_id")}/result", 0)
                .getJSONArray("deliverables")
            assertEquals(1, listed.length())
            val card=listed.getJSONObject(0)
            assertEquals(setOf("name", "kind"), card.keySet())
            assertEquals("card", card.getString("kind"))
            assertEquals("默认工作区验收", card.getString("name"))
            assertFalse(card.has("reference"))
        }
    }

    private fun reportedFile(h: Fixture): JSONObject {
        h.configureWorkers()
        assertTrue(h.conversation.submit(Fixture.DH_SEED))
        h.await(60) { h.owner.read("demo").getJSONArray("tickets").optJSONObject(0)?.optString("state") == "completed" }
        val demoId=h.owner.read("demo").getJSONArray("tickets").getJSONObject(0).getString("ticket_id")
        return h.owner.read("demo", "ticket/$demoId/result", 0).getJSONArray("deliverables")
            .getJSONObject(0).getJSONObject("reference")
    }

    private fun handOver(h: Fixture, reference: JSONObject) {
        val message=PersonalMessage(MessageId.new(), "user", "把 demo 交付的文件原样交给 personal 库。", 9001)
        h.store.transaction { put(message) }
        val dispatch=h.history.dispatchOrigin(message.id.value, message.at)
        h.assistant(dispatch, "handover", h.access()).tools
            .single { it.spec.name == "send_request" }
            .execute(JSONObject().put("project", "personal")
                .put("brief", "把 demo 交付的文件原样交给 personal，写清这是一份交接文件，并把文件作为附件带上。")
                .put("attachments", JSONArray().put(JSONObject().put("name", Fixture.DH_FILE).put("ref", reference)))
                .toString())
    }

    /** LC01-LC09: answer, read a card, ask a running workspace, then file one request only at confirmation. */
    @Test fun liveConversationAnswersReadsAndFilesOneRequestOnlyAtConfirmation() {
        Fixture(temporary.newFolder(), liveConversation = true).use { h ->
            h.cards.create(Fixture.LIVE_CARD, "报销流程：先填报销单，部门主任签字，月底前交发票。", "报销")
            // LC03 needs a workspace that already holds one running request; its worker is held until close.
            assertTrue(h.conversation.submit(Fixture.LIVE_SEED))
            assertTrue(h.frontDone.await(10, TimeUnit.SECONDS))
            h.configureWorkers()
            if (!h.workerEntered.await(15, TimeUnit.SECONDS)) fail("demo never started: " + h.owner.read("demo"))
            h.await { h.owner.read("demo").getJSONArray("tickets").optJSONObject(0)?.optString("state") == "working" }
            val demoTriggers = h.owner.read("demo").getJSONArray("triggers").length()
            val runningState = h.owner.read("demo").getJSONArray("tickets").getJSONObject(0).getString("state")

            val trace = JSONArray()
            val deltas = mutableListOf<Int>()
            fun personalTriggers() = h.owner.read("personal").getJSONArray("triggers").length()
            fun toolResult(id: String): String {
                val messages = h.requests.filter { it.model == "front" }.flatMap { it.messages }.filter { it.role == Role.TOOL }
                return messages.lastOrNull { it.toolCallId == id }?.content
                    ?: throw AssertionError("No tool result $id; seen " + messages.map { it.toolCallId to it.content.orEmpty().take(160) })
            }
            fun toolsFor(step: Int): List<String> = h.liveToolCalls.filter { it.first == step }.map { it.second }
            fun frontRounds(text: String): Int = h.requests.count { request ->
                request.model == "front" && request.messages.lastOrNull { it.role == Role.USER }?.content == text
            }
            fun awaitReply(before: Set<String>): HistoryRepository.Entry {
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                while (System.nanoTime() < until) {
                    h.owner.wake()
                    h.savedConversation().lastOrNull { it.role == "assistant" && it.id !in before &&
                        !it.id.startsWith("workspace-result-") && !it.id.startsWith("chief-result-") }?.let { return it }
                    Thread.sleep(20)
                }
                throw AssertionError("No saved assistant reply after a turn")
            }
            fun submit(text: String): HistoryRepository.Entry {
                val before = h.savedConversation().map { it.id }.toSet()
                assertTrue(h.conversation.submit(text))
                return awaitReply(before)
            }
            fun record(step: Int, edge: String, tools: List<String>, before: Int, reply: String, extra: JSONObject = JSONObject()) {
                val after = personalTriggers()
                deltas.add(after - before)
                trace.put(JSONObject().put("step", step).put("edge", edge).put("tools", JSONArray(tools))
                    .put("personalTriggersBefore", before).put("personalTriggersAfter", after)
                    .put("reply", reply.take(200)).apply { extra.keys().forEach { key -> put(key, extra.get(key)) } })
            }

            // Step 1: LC02 then LC06 — read the card and answer from it, filing nothing.
            val before1 = personalTriggers()
            val reply1 = submit(Fixture.LIVE_STEP_1)
            val card = JSONObject(toolResult("live-1"))
            assertEquals("LC02: step 1 must read the card", listOf("read_card"), toolsFor(1))
            assertEquals("LC02: the host must return the real card", "found", card.getString("status"))
            assertTrue("LC02: the card body must be the seeded one", card.getString("text").contains("部门主任"))
            assertTrue(reply1.content.isNotBlank())
            record(1, "LC02->LC06", toolsFor(1), before1, reply1.content, JSONObject().put("card", card.getJSONObject("card")))

            // Step 2: three plain answers, each LC01, no dispatch and no waiting.
            val before2 = personalTriggers()
            val replies2 = listOf(Fixture.LIVE_RULE_1, Fixture.LIVE_RULE_2, Fixture.LIVE_RULE_3).map(::submit)
            assertEquals("LC01: step 2 must answer without tools", emptyList<String>(), toolsFor(2))
            assertEquals(3, replies2.count { it.content.isNotBlank() })
            record(2, "LC01x3", toolsFor(2), before2, replies2.joinToString(" | ") { it.content })

            // Step 3: LC03 then LC08 — read the running workspace and match its real state.
            val before3 = personalTriggers()
            val reply3 = submit(Fixture.LIVE_STEP_3)
            val read3 = JSONObject(toolResult("live-3")).getJSONObject("result")
            assertEquals("LC03: step 3 must read the workspace", listOf("read_result"), toolsFor(3))
            assertEquals("LC08: the answer must reflect the workspace store", runningState,
                read3.getJSONArray("tickets").getJSONObject(0).getString("state"))
            assertTrue(reply3.content.isNotBlank())
            record(3, "LC03->LC08", toolsFor(3), before3, reply3.content, JSONObject().put("workspaceState", runningState))

            // Step 4: LC04 then LC09 — one request to personal with the settled text as an attachment.
            val before4 = personalTriggers()
            val reply4 = submit(Fixture.LIVE_STEP_4)
            assertEquals("LC04: step 4 must hand the work over once", listOf("send_request"), toolsFor(4))
            assertEquals("LC04: exactly one new request", before4 + 1, personalTriggers())
            assertEquals("LC09: the hand-over buys exactly one extra model request", 2, frontRounds(Fixture.LIVE_STEP_4))
            assertEquals("LC09: the saved reply is the scripted model's own words",
                "已交给 personal 记成卡片。", reply4.content)
            assertEquals("LC04: the request text is the agreed brief", Fixture.LIVE_BRIEF,
                h.owner.read("personal").getJSONArray("triggers").getJSONObject(0).getString("preview"))
            assertFalse("LC04: the user's wording is not handed to the worker",
                h.owner.read("personal").getJSONArray("triggers").getJSONObject(0).getString("preview").contains(Fixture.LIVE_STEP_4))
            val origin = h.store.messages().single { it.role == "user" && it.content == Fixture.LIVE_STEP_4 }
            val dispatch = h.history.dispatchOrigin(origin.id.value, origin.at)
            val attachments = RequestAttachments(File(h.data, "request-attachments"))
                .find(requireNotNull(dispatch.libraryId), dispatch.messageId, "personal")
            assertEquals("LC04: one attachment travels with the request", 1, attachments.size)
            assertEquals("LC04: the attachment is what step 2 settled", Fixture.LIVE_SETTLED,
                File(File(File(h.data, "request-attachments"), "objects"), attachments.single().sha256).readText())
            record(4, "LC04->LC09", toolsFor(4), before4, reply4.content,
                JSONObject().put("attachment", attachments.single().name).put("attachmentSha256", attachments.single().sha256))
            h.await(60) { h.owner.read("personal").getJSONArray("tickets").optJSONObject(0)?.optString("state") == "completed" }

            // The same original cannot be handed over twice; the ticket count stays one.
            val duplicate = JSONObject(h.assistant(dispatch, "duplicate", h.access()).tools
                .single { it.spec.name == AssistantTools.SEND_REQUEST }.execute(JSONObject().put("project", "personal")
                    .put("brief", Fixture.LIVE_BRIEF)
                    .put("attachments", JSONArray().put(JSONObject().put("name", Fixture.LIVE_ATTACHMENT).put("text", Fixture.LIVE_SETTLED)))
                    .toString()))
            assertEquals("duplicate", duplicate.getString("received"))
            assertEquals(1, h.owner.read("personal").getInt("tickets_total"))

            // Step 5: LC03 then LC08 again — read personal and report the delivered result, filing nothing.
            val before5 = personalTriggers()
            val reply5 = submit(Fixture.LIVE_STEP_5)
            val read5 = JSONObject(toolResult("live-5")).getJSONObject("result")
            assertEquals("LC03: step 5 must read personal", listOf("read_result"), toolsFor(5))
            assertEquals("LC08: step 5 must report the real delivered state", "completed",
                read5.getJSONArray("tickets").getJSONObject(0).getString("state"))
            assertEquals("LC08: reading personal files no request", before5, personalTriggers())
            assertEquals("LC08: the ticket count stays one", 1, h.owner.read("personal").getInt("tickets_total"))
            assertTrue(reply5.content.isNotBlank())
            record(5, "LC03->LC08", toolsFor(5), before5, reply5.content)

            assertEquals("Only the confirmation creates a request", listOf(0, 0, 0, 1, 0), deltas)
            assertEquals("LC03/LC08: reading the running workspace leaves its triggers unchanged", demoTriggers,
                h.owner.read("demo").getJSONArray("triggers").length())
            h.snapshot("live-conversation", JSONObject().put("trace", trace)
                .put("toolCalls", JSONArray(h.liveToolCalls.map { JSONObject().put("step", it.first).put("tool", it.second) }))
                .put("triggerDeltas", JSONArray(deltas)).put("duplicate", duplicate)
                .put("settled", Fixture.LIVE_SETTLED).put("demoTriggers", demoTriggers)
                .put("personalTickets", h.owner.read("personal").getInt("tickets_total")))
        }
    }

    @Test fun newLibraryRoutesUnspecifiedCardWorkToPersonalAndKeepsExplicitTargets() {
        Fixture(temporary.newFolder(), personalCardTask = true).use { h ->
            h.configureWorkers()
            assertTrue(h.settings.agentDirectories.isEmpty())
            val directory = h.taskHarness.workspaces().getJSONArray("workspaces")
            assertEquals(1, directory.length())
            assertEquals("personal", directory.getJSONObject(0).getString("project"))
            assertTrue(directory.getJSONObject(0).getString("scope").isNotBlank())
            h.await { h.owner.read("personal").getJSONObject("master").optBoolean("exists") }
            assertTrue(h.conversation.submit("请在个人库创建一张名为默认工作区验收的卡片。", "", emptyList(), trace = "personal-default"))
            h.await { h.savedResults().any { it.contains("个人卡片已保存") } }
            val reopened = PersonalStore(JdbcLedger(File(h.data, "personal.sqlite3")))
            val card = reopened.findByTitle("默认工作区验收").single()
            assertTrue(card.document.contains("personal-edit-proof"))
            val personal = h.owner.read("personal")
            assertEquals(1, personal.getJSONArray("triggers").length())
            assertEquals("completed", personal.getJSONArray("tickets").getJSONObject(0).getString("state"))
            val front = h.requests.first { it.model == "front" }
            assertFalse(front.tools.single { it.name == "send_request" }.parameters.first { it.name == "project" }.required)
            assertEquals(listOf("send_request", "read_result", "ask_workspace", "search_cards", "read_card", "submit_reply"), front.tools.map { it.name })

            synchronized(h.lock) { h.settings = h.settings.copy(agentDirectories = listOf(
                AgentDirectory(h.workspace.path, true, projectId = "demo")),
                roleModels = h.settings.roleModels.copy(orchestrator = RoleModelProfile("deepseek", emptyMap()))) }
            h.owner.refresh()
            val msg = PersonalMessage(MessageId.new(), "user", "指定交给 demo", 321)
            h.store.transaction { put(msg) }
            val submit = h.assistant(h.history.dispatchOrigin(msg.id.value, msg.at), "explicit", h.access())
                .tools.single { it.spec.name == "send_request" }
            assertEquals("invalid_arguments", assertThrows(ToolProblem::class.java) {
                submit.execute("""{"project":"unknown","brief":"请让 demo 工作区把这次用户指定的内容整理成一份完整结果。"}""")
            }.code)
            val rejected = h.owner.read("demo")
            assertEquals(0, rejected.getJSONArray("triggers").length())
            val explicit = JSONObject(submit.execute("""{"project":"demo","brief":"请让 demo 工作区把这次用户指定的内容整理成一份完整结果。"}"""))
            val other = h.owner.read("demo")
            assertEquals("demo", explicit.getString("project"))
            assertEquals(1, other.getJSONArray("triggers").length())
            assertEquals(1, h.owner.read("personal").getJSONArray("triggers").length())
            h.snapshot("personal-default", JSONObject().put("directory", directory).put("personal", personal)
                .put("refused", rejected).put("explicit", explicit).put("other", other)
                .put("card", card.document).put("conversation", JSONArray(h.savedResults())))
        }
    }

    @Test fun attentionReplyIsSavedInTheOriginalConversationAndDeliveredToTheSameTicketOnce() {
        Fixture(temporary.newFolder(), attentionTask = true).use { h ->
            h.configureWorkers()
            assertTrue(h.conversation.submit("请核对输入。"))
            h.await { h.taskHarness.questions().length() == 1 }
            val question = h.taskHarness.questions().getJSONObject(0)
            assertEquals("请提供核对范围。", question.getString("text"))
            val reply = JSONObject(question.toString()).put("decision", "input").put("note", "只核对首行")
            assertTrue(h.taskHarness.answer(reply, "").getBoolean("ok"))
            h.await { h.owner.read("demo").getJSONArray("tickets").getJSONObject(0).getString("state") == "completed" }
            assertTrue(h.taskHarness.answer(reply, "").getBoolean("ok"))
            assertThrows(CompletionException::class.java) {
                h.taskHarness.answer(JSONObject(reply.toString()).put("note", "核对末行"), "")
            }
            val saved = h.store.messages().filter { it.role == "user" && it.content == "只核对首行" }
            assertEquals(1, saved.size)
            assertTrue(saved.single().id.value.startsWith("attention-answer-"))
            assertEquals(0, h.taskHarness.questions().length())
            assertEquals(1, h.owner.read("demo").getInt("tickets_total"))
            assertTrue(h.requests.any { it.model == "worker" && it.messages.any { m -> m.content.orEmpty().contains("只核对首行") } })
        }
    }

    @Test fun stoppedWorkRemovesItsQuestionAndRejectsTheOldAnswer() {
        Fixture(temporary.newFolder(), attentionTask = true).use { h ->
            h.configureWorkers()
            assertTrue(h.conversation.submit("请核对输入。"))
            h.await { h.taskHarness.questions().length() == 1 }
            val question = h.taskHarness.questions().getJSONObject(0)
            val ticket = h.owner.read("demo").getJSONArray("tickets").getJSONObject(0).getString("ticket_id")
            h.owner.change("demo", ticket, "cancel")
            h.await { h.taskHarness.questions().length() == 0 }
            val reply = JSONObject(question.toString()).put("decision", "input").put("note", "只核对首行")
            val failure = assertThrows(CompletionException::class.java) { h.taskHarness.answer(reply, "") }
            assertTrue(failure.cause?.message.orEmpty().contains("问题已变化"))
        }
    }

    @Test fun harnessOwnerKeepsFailedCloseOwnedAndCreatesTheReplacementAfterConfirmedClose() {
        Fixture(temporary.newFolder()).use { h ->
            val original = h.taskHarness
            val observations = mutableListOf<String>()
            val creations = AtomicInteger()
            var allowClose = false
            var createsBeforeFirstClose = -1
            var entryClosedDuringStop = false
            var closeRequests = 0
            var closeConfirmed = 0
            var replacementRefreshed = false
            lateinit var owner: TaskHarnessOwner<Unit, DesktopTaskHarness>
            owner = TaskHarnessOwner<Unit, DesktopTaskHarness>(DesktopTaskHarness::refresh) {
                if (creations.incrementAndGet() == 1) {
                    observations += "create:first"
                    object : DesktopTaskHarness by original {
                        override fun close() {
                            closeRequests += 1
                            if (closeRequests == 1) {
                                createsBeforeFirstClose = creations.get()
                                entryClosedDuringStop = owner.currentOrNull() == null
                            }
                            observations += "close requested"
                            check(allowClose) { "Close not confirmed" }
                            original.close()
                            closeConfirmed += 1
                            observations += "close confirmed"
                        }
                    }
                } else {
                    observations += "create:replacement"
                    h.openOwner()
                    val replacement = h.taskHarness
                    object : DesktopTaskHarness by replacement {
                        override fun refresh() {
                            replacement.refresh()
                            replacementRefreshed = true
                            observations += "replacement refreshed"
                        }
                    }
                }
            }
            val opened = owner.select(Unit)
            try {
                assertSame(opened, owner.select(Unit))
                val failedClose = assertThrows(IllegalStateException::class.java) { owner.select(Unit, restart = true) }
                val failedCurrent = assertThrows(IllegalStateException::class.java) { owner.current() }
                assertSame(failedClose, failedCurrent)
                assertFalse(owner.isCurrent(opened))
                val failedCloseRequests = closeRequests
                val creationsAfterFailedClose = creations.get()
                val oldInstanceCurrentAfterFailedClose = owner.isCurrent(opened)
                val currentErrorAfterFailedClose = failedCurrent.javaClass.name
                assertEquals(listOf("create:first", "close requested"), observations)

                allowClose = true
                val replacement = owner.select(Unit, restart = true)
                assertSame(replacement, owner.current())
                assertTrue(owner.isCurrent(replacement))
                assertFalse(owner.isCurrent(opened))
                assertEquals("superagent-workspace-v1", replacement.read("demo").getString("protocol"))
                val confirmedIndex = observations.indexOf("close confirmed")
                val replacementIndex = observations.indexOf("create:replacement")
                val replacementCreatedAfterConfirmedClose = confirmedIndex >= 0 && replacementIndex > confirmedIndex

                val persistFailure = IllegalStateException("TH07 persist failed")
                val persistEvidence = TaskHarnessOwner<Unit, DesktopTaskHarness>({}) { original }.use { failing ->
                    val thrown = assertThrows(IllegalStateException::class.java) {
                        failing.select(Unit, persist = { throw persistFailure })
                    }
                    assertSame(persistFailure, thrown)
                    assertNull(failing.currentOrNull())
                    val fromCurrent = assertThrows(IllegalStateException::class.java) { failing.current() }
                    assertSame(thrown, fromCurrent)
                    JSONObject().put("phase", "persist").put("error", thrown.javaClass.name)
                        .put("hasCurrent", failing.currentOrNull() != null)
                        .put("sameErrorFromCurrent", thrown === fromCurrent)
                }
                val createFailure = IllegalStateException("TH07 create failed")
                val createEvidence = TaskHarnessOwner<Unit, DesktopTaskHarness>({}) { throw createFailure }.use { failing ->
                    val thrown = assertThrows(IllegalStateException::class.java) { failing.select(Unit) }
                    assertSame(createFailure, thrown)
                    assertNull(failing.currentOrNull())
                    val fromCurrent = assertThrows(IllegalStateException::class.java) { failing.current() }
                    assertSame(thrown, fromCurrent)
                    JSONObject().put("phase", "create").put("error", thrown.javaClass.name)
                        .put("hasCurrent", failing.currentOrNull() != null)
                        .put("sameErrorFromCurrent", thrown === fromCurrent)
                }

                h.snapshot("task-harness-close", JSONObject()
                    .put("observations", JSONArray(observations))
                    .put("createsBeforeFirstClose", createsBeforeFirstClose)
                    .put("entryClosedDuringStop", entryClosedDuringStop)
                    .put("closeRequestsBeforeConfirmation", failedCloseRequests)
                    .put("creationsAfterFailedClose", creationsAfterFailedClose)
                    .put("currentErrorAfterFailedClose", currentErrorAfterFailedClose)
                    .put("oldInstanceIsCurrentAfterFailedClose", oldInstanceCurrentAfterFailedClose)
                    .put("closeConfirmed", closeConfirmed)
                    .put("replacementCreatedAfterConfirmedClose", replacementCreatedAfterConfirmedClose)
                    .put("replacementRefreshed", replacementRefreshed)
                    .put("oldInstanceIsCurrentAfterReplacement", owner.isCurrent(opened))
                    .put("failures", JSONArray().put(persistEvidence).put(createEvidence)))
            } finally {
                allowClose = true
                owner.close()
            }
        }
    }

    @Test fun harnessSwitchRejectsConcurrentRequestsUntilTheOldHarnessCloses() {
        Fixture(temporary.newFolder()).use { h ->
            val original = h.taskHarness
            val closing = CountDownLatch(1)
            val releaseClose = CountDownLatch(1)
            val replacementConfirmed = AtomicBoolean(false)
            val creations = AtomicInteger()
            val replacements = AtomicInteger()
            val pool = Executors.newFixedThreadPool(6)
            TaskHarnessOwner<Unit, DesktopTaskHarness>(DesktopTaskHarness::refresh) {
                if (creations.incrementAndGet() == 1) object : DesktopTaskHarness by original {
                    override fun close() {
                        closing.countDown()
                        check(releaseClose.await(10, TimeUnit.SECONDS))
                        original.close()
                        replacementConfirmed.set(true)
                    }
                }
                else {
                    check(replacementConfirmed.get()) { "TH03: created replacement before current backend closed" }
                    replacements.incrementAndGet()
                    h.openOwner()
                    h.taskHarness
                }
            }.use { owner ->
                val old = owner.select(Unit)
                val oldActivation = owner.activation()
                try {
                    val first = pool.submit<DesktopTaskHarness> { owner.select(Unit, restart = true) }
                    assertTrue("TH02: old backend never entered close", closing.await(10, TimeUnit.SECONDS))
                    val competingSelection = CountDownLatch(1)
                    val second = pool.submit<DesktopTaskHarness> {
                        competingSelection.countDown()
                        owner.select(Unit)
                    }
                    assertTrue(competingSelection.await(10, TimeUnit.SECONDS))
                    val readers = List(4) {
                        pool.submit {
                            assertThrows(IllegalStateException::class.java) { owner.current() }
                            assertThrows(IllegalStateException::class.java) {
                                owner.start { error("TH02: attempted to start a fallback backend") }
                            }
                            assertFalse("TH02: old request can still use the retired backend", owner.isCurrent(old))
                        }
                    }
                    readers.forEach { it.get(10, TimeUnit.SECONDS) }
                    assertEquals("TH03: old close still pending", 0, replacements.get())
                    releaseClose.countDown()
                    val replacement = first.get(10, TimeUnit.SECONDS)
                    assertSame(replacement, second.get(10, TimeUnit.SECONDS))
                    assertSame(replacement, owner.current())
                    assertEquals(1, replacements.get())
                    assertNotEquals(oldActivation, owner.activation())
                    assertFalse("TH06: an old request must remain retired after replacement", owner.isCurrent(old))
                } finally {
                    releaseClose.countDown()
                    pool.shutdown()
                }
            }
        }
    }

    /**
     * Only the old two-layer `superagent` chain keeps a question inbox beside the conversation.
     * This builds that chain directly so it can be deleted together with `superagent`.
     */
    @Test fun oldTwoLayerAssistantQuestionUsesTheHarnessAndRejectsAnOldWorkspaceScope() {
        val root = temporary.newFolder()
        val data = File(root, "data").apply { mkdirs() }
        val config = File(root, "config").apply { mkdirs() }
        val workspace = File(root, "workspace").apply { mkdirs() }
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val cards = CardRepository(store, File(data, "cards"))
        val log = DiagnosticLog(File(data, "diagnostics"), "legacy-question", freeSpace = { Long.MAX_VALUE })
        var settings = AppSettings(agentDirectories = listOf(AgentDirectory(workspace.path, writable = true, projectId = "demo")))
        val delivered = mutableListOf<Pair<String, String>>()
        val gateway = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("no model in this test")
        }
        fun open(): Pair<DesktopSuperAgent, DesktopTaskHarness> {
            lateinit var runtime: DesktopSuperAgent
            runtime = DesktopSuperAgent(data, config, { settings }, Any(), store, cards, desktopPublicPrivacy(),
                gateway, CardSources(File(config, "mounts.json")), log,
                { error("no conversation in this test") }, { error("no history in this test") },
                object : DesktopPeerAuthority {
                    override fun current(): String? = null
                    override fun <T> withCurrent(action: (String?) -> T): T = action(null)
                }, {}, platform = DesktopRuntime.company)
            val harness = desktopSuperAgentHarness(
                File(data, "native-runtime/question-contract.sqlite3"),
                activePhone = { null },
                receiveAnswer = { message, note, id, _ ->
                    assertTrue(message.contains(note))
                    delivered += id to note
                    true
                },
            ) { runtime }
            return runtime to harness
        }
        fun respond(question: JSONObject, note: String) = JSONObject(question.toString())
            .put("decision", "input").put("note", note)

        val (firstRuntime, before) = open()
        try {
            val old = before.ask("demo", "first", "核对哪一版？", emptyList())
            assertEquals(old.toString(), before.ask("demo", "first", "核对哪一版？", emptyList()).toString())
            // TQ03: the assistant's own question is answered in the conversation and is not listed.
            assertEquals(0, before.questions().length())
            settings = settings.copy(agentDirectories = settings.agentDirectories.map { it.copy(writable = false) })
            assertThrows(IllegalStateException::class.java) { before.answer(respond(old, "第一版"), "") }
            assertTrue(delivered.isEmpty())

            val current = before.ask("demo", "second", "核对哪一版？", emptyList())
            firstRuntime.close()
            val (secondRuntime, reopened) = open()
            try {
                assertEquals(0, reopened.questions().length())
                assertTrue(reopened.answer(respond(current, "第二版"), "").getBoolean("ok"))
                assertTrue(reopened.answer(respond(current, "第二版"), "").getBoolean("ok"))
                assertEquals(listOf("answer-" + current.getString("version") to "第二版"), delivered)
                assertEquals(0, reopened.questions().length())
            } finally { secondRuntime.close() }
        } finally {
            runCatching { firstRuntime.close() }
            log.close()
        }
    }

    @Test fun panelReturnsOriginalConflictAndReopensTheSameSettingsAfterScopeRotates() {
        Fixture(temporary.newFolder()).use { h ->
            val firstScope = h.owner.scope("demo")
            fun call(method: String, path: String, scope: String, body: JSONObject? = null): JSONObject {
                val args = JSONObject().put("project", "demo").put("workspaceId", "demo")
                    .put("workspaceBinding", scope).put("method", method).put("path", path)
                body?.let { args.put("body", it.toString()) }
                return h.owner.panel(WorkspacePanelRequest.parse(args))
            }
            fun eval(reply: JSONObject): JSONObject {
                assertEquals(200, reply.getInt("status"))
                return JSONObject(reply.getString("body")).getJSONObject("blocks").getJSONObject("eval")
            }
            val first = eval(call("GET", "settings", firstScope))
            var revision = first.getLong("revision")
            val timeouts = 181..183
            for (timeout in timeouts) {
                val change = JSONObject().put("value", first.getJSONObject("value").put("timeoutSeconds", timeout))
                    .put("revision", revision)
                val accepted = call("PUT", "settings/eval", firstScope, change)
                assertEquals("HA04: expected save receipt, got $accepted", 200, accepted.getInt("status"))
                val receipt = JSONObject(accepted.getString("body"))
                assertTrue(receipt.getBoolean("restarting"))
                assertEquals(++revision, receipt.getLong("revision"))
                val stale = call("PUT", "settings/eval", firstScope, change)
                assertEquals("HA07: stale write during Runtime restart returned $stale", 409, stale.getInt("status"))
                assertEquals("Settings changed. Reload before saving.", JSONObject(stale.getString("body")).getString("error"))
            }
            h.settings = h.settings.copy(agentDirectories = h.settings.agentDirectories.map { it.copy(writable = false) })
            val nextScope = h.owner.scope("demo")
            assertNotEquals(firstScope, nextScope)
            assertThrows(IllegalArgumentException::class.java) { call("GET", "settings", firstScope) }
            h.reopen()
            val saved = eval(call("GET", "settings", nextScope))
            assertEquals(first.getLong("revision") + timeouts.count(), saved.getLong("revision"))
            assertEquals(timeouts.last, saved.getJSONObject("value").getInt("timeoutSeconds"))
        }
    }

    @Test fun assistantOriginalWaitsForConfigurationThenCreatesARealFileAndReturnsToTheOriginalConversation() {
        Fixture(temporary.newFolder()).use { h ->
            val text = "@demo 请将 input.txt 原样复制到 result.txt，并给我结果。"
            assertTrue(h.conversation.submit(text))
            assertTrue(h.frontDone.await(10, TimeUnit.SECONDS))
            val waiting = h.owner.read("demo")
            h.snapshot("directory", h.owner.workspaces())
            assertEquals(1, waiting.getJSONArray("triggers").length())
            assertEquals(0, waiting.getInt("tickets_total"))
            assertFalse(waiting.getJSONObject("master").getBoolean("exists"))
            assertEquals(0, h.workerCalls.get())
            assertFalse(File(h.workspace, "result.txt").exists())
            val original = h.store.messages().single { it.role == "user" }
            assertEquals(text, original.content)
            h.snapshot("original", JSONObject().put("id", original.id.value).put("text", original.content).put("brief", Fixture.SOURCE_BRIEF).put("at", original.at))
            h.snapshot("registered", waiting)
            h.snapshot("waiting", waiting)

            h.configureWorkers()
            assertTrue(h.workerEntered.await(15, TimeUnit.SECONDS))
            val working = h.owner.read("demo")
            assertEquals(1, working.getInt("tickets_total"))
            assertEquals("working", working.getJSONArray("tickets").getJSONObject(0).getString("state"))
            assertTrue(h.requests.filter { it.model == "worker" }.all { request ->
                request.messages.first().content.orEmpty().contains("Entry repository instruction") &&
                    request.messages.any { it.content.orEmpty().contains(Fixture.SOURCE_BRIEF) }
            })
            h.snapshot("working", working)
            h.workerRelease.countDown()
            h.await {
                h.owner.wake()
                val view = h.owner.read("demo")
                File(h.workspace, "result.txt").isFile && view.getJSONArray("tickets").optJSONObject(0)?.optString("state") == "completed" &&
                    !view.getJSONObject("master").getBoolean("running") && view.getInt("waiting_total") == 0 &&
                    h.input in h.savedResults()
            }
            assertEquals(h.input, File(h.workspace, "result.txt").readText())
            assertEquals(listOf("run"), File(h.workspace, "executions.log").readLines())
            val delivered = h.owner.read("demo")
            val ticket = delivered.getJSONArray("tickets").getJSONObject(0)
            val page = h.owner.read("demo", "ticket/" + ticket.getString("ticket_id") + "/result")
            assertTrue(page.getString("text").contains("source-marker"))
            val secondPage = h.owner.read("demo", page.getString("next_query"))
            assertEquals(h.input, page.getString("text") + secondPage.getString("text"))
            assertTrue(secondPage.isNull("next_query"))
            assertEquals(1, h.shellCalls.get())
            assertEquals("opaque-old-ticket-data", h.legacy.readText())
            assertFalse(File(h.data, "workspace-chiefs/work-orders.sqlite3").exists())
            assertTrue(h.requests.filter { it.model == "front" }.first().tools.any { spec ->
                spec.name == "send_request" && spec.parameters.map { it.name } == listOf("project", "brief", "attachments")
            })
            h.snapshot("delivered", delivered);h.snapshot("result-page", page);h.snapshot("result-page-2", secondPage)
            val before = h.requests.size
            val results = h.savedResults()
            h.snapshot("delivery-proof", JSONObject().put("input", h.input).put("file", File(h.workspace, "result.txt").readText())
                .put("executions", JSONArray(File(h.workspace, "executions.log").readLines())).put("results", JSONArray(results))
                .put("requests", before).put("shellCalls", h.shellCalls.get()).put("legacy", h.legacy.readText()))
            h.reopen()
            val reopened = h.owner.read("demo")
            assertEquals("completed", reopened.getJSONArray("tickets").getJSONObject(0).getString("state"))
            assertFalse(reopened.getJSONObject("master").getBoolean("needsResume"))
            assertEquals(results, h.savedResults());assertEquals(before, h.requests.size)
            assertEquals(1, h.shellCalls.get());assertEquals(h.input, File(h.workspace, "result.txt").readText())
            assertEquals(listOf("run"), File(h.workspace, "executions.log").readLines())
            h.snapshot("reopened", reopened)
            h.snapshot("reopened-proof", JSONObject().put("file", File(h.workspace, "result.txt").readText())
                .put("executions", JSONArray(File(h.workspace, "executions.log").readLines())).put("results", JSONArray(h.savedResults()))
                .put("requests", h.requests.size).put("shellCalls", h.shellCalls.get()).put("legacy", h.legacy.readText()))
        }
    }

    @Test fun assistantRoutesAComplexTaskAndTwoNativeSubagentsReturnVerifiedResults() {
        Fixture(temporary.newFolder(), delegate = true).use { h ->
            val text = "@demo 请分别提取 input.txt 的资料标记、复核数值，汇总到 delegated.txt 后回报。"
            h.configureWorkers()
            assertTrue(h.conversation.submit(text))
            assertTrue(h.frontDone.await(10, TimeUnit.SECONDS))
            assertTrue("SA01: both delegated model sessions were not entered", h.childrenEntered.await(15,TimeUnit.SECONDS))
            assertTrue("SA03: the parent did not queue its additional instruction", h.supplementSent.await(10,TimeUnit.SECONDS))
            val during = h.owner.read("demo")
            assertEquals("working",during.getJSONArray("tickets").getJSONObject(0).getString("state"))
            assertEquals(0,h.owner.read("other").getInt("tickets_total"))
            h.workerRelease.countDown()
            h.await(timeoutSeconds = 60) {
                h.owner.wake()
                val ticket=h.owner.read("demo").getJSONArray("tickets").optJSONObject(0)
                if (ticket?.optString("state") == "person/failed") {
                    val facts = h.shellFailures()
                    h.snapshot("delegation-failure", JSONObject().put("ticket", ticket).put("shell", facts))
                    fail("SJ05: delegated task failed before delivering its shell result. Ticket: $ticket. Shell diagnostics: $facts")
                }
                h.savedResults().any { it.contains("source-marker 42") } &&
                    ticket?.optString("state")=="completed" &&
                    ticket.optJSONObject("worker")?.optJSONObject("turnStatus")?.optString("state")=="completed"
            }
            assertEquals("source-marker 42\n",File(h.workspace,"delegated.txt").readText())
            assertFalse(File(h.other,"delegated.txt").exists())
            assertEquals("wrong-workspace 9001\n",File(h.other,"input.txt").readText())
            val original=h.store.messages().single { it.role=="user" }
            assertEquals(text,original.content)
            val worker=h.requests.filter { it.model=="worker" }
            val childRequests=worker.filter { request -> request.tools.none { it.name=="orchestrator_report" } }
            val childIds=childRequests.mapNotNull { it.diagnostic?.businessRefs?.optString("sessionId") }.toSet()
            assertEquals("SA01: child work shared a session",2,childIds.size)
            assertTrue(childIds.all{it.startsWith("subagent-")})
            assertEquals("SA05: released model sessions did not match the delegated sessions",childIds,h.closedChildSessions.toSet())
            assertTrue(childRequests.all{it.tools.any{tool->tool.name=="shell"} &&
                it.diagnostic?.businessRefs?.optString("workspaceId")=="demo"})
            val supplement="Confirm that you use the first row only."
            val supplementalRequests=childRequests.filter { request -> request.messages.any { it.content==supplement } }
            val supplementalSession=supplementalRequests.mapNotNull { it.diagnostic?.businessRefs?.optString("sessionId") }.distinct().single()
            val supplementalContent=supplementalRequests.first().messages.single { it.content==supplement }.content
            val parent=worker.filter { it.tools.any { tool->tool.name=="orchestrator_report" } }
            assertTrue(parent.any { request -> childIds.all { id ->
                request.messages.any { it.content.orEmpty().contains("Subagent $id completed.") }
            } })
            assertTrue(parent.any { request -> request.messages.any { it.content.orEmpty().contains("Shell job ") &&
                it.content.orEmpty().contains("source-marker 42") } })
            val rootShell=parent.flatMap { it.messages }.filter { it.role==Role.TOOL }.mapNotNull {
                runCatching { JSONObject(it.content.orEmpty()) }.getOrNull()
            }.first { it.optString("status")=="running" && it.has("job_id") }
            val jobId=rootShell.getString("job_id")
            val jobEvents=h.log.traceIds().flatMap { trace ->
                val events=h.log.readTrace(trace)
                (0 until events.length()).map(events::getJSONObject)
            }.filter { it.getJSONObject("businessRefs").optString("jobId")==jobId }
            val resultExit=jobEvents.single { it.optString("eventType")=="shell.exited" }
            val exit=JSONObject(h.log.readEvidence(resultExit.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            val resultReady=jobEvents.single { it.optString("eventType")=="shell.sandbox.ready" }
            val ready=JSONObject(h.log.readEvidence(resultReady.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            assertEquals("SJ04: promotion changed the underlying process",ready.getLong("pid"),exit.getLong("pid"))
            assertTrue("SJ05: no physical job exit",exit.getBoolean("processTreeExited"))
            h.snapshot("delegated-result",JSONObject().put("originalId",original.id.value).put("result",File(h.workspace,"delegated.txt").readText())
                .put("workspaceId","demo").put("otherTickets",h.owner.read("other").getInt("tickets_total"))
                .put("agents",JSONArray(childIds)).put("releasedAgents",JSONArray(h.closedChildSessions))
                .put("job",rootShell).put("jobReady",ready).put("jobExit",exit).put("results",JSONArray(h.savedResults()))
                .put("parentMessages",JSONArray(parent.last().messages.map { it.content.orEmpty() }))
                .put("supplementSession",supplementalSession).put("supplementContent",supplementalContent))
        }
    }

    @Test fun aVoiceOriginalGetsAnAssistantSummaryAndPlaysItOnce() {
        Fixture(temporary.newFolder(), spokenSummary=true).use { h ->
            val captureId="superagent-spoken-original"
            val original="@demo 把 input.txt 复制到 result.txt，完成后用一句话告诉我。"
            h.configureWorkers()
            assertTrue(h.conversation.submitVoice(captureId,original,"[]"))
            assertTrue(h.frontDone.await(10,TimeUnit.SECONDS))
            assertTrue(h.workerEntered.await(15,TimeUnit.SECONDS))
            // The workspace's acknowledgement no longer enters the conversation (the assistant has
            // already said who has the work), so acceptance is read from the workspace's own records.
            h.await { h.owner.wake();h.owner.read("demo").getJSONArray("tickets").optJSONObject(0)?.optString("state") == "working" }
            assertFalse("LC14: the acknowledgement is not shown again", h.savedResults().contains("已收到原始需求。"))
            assertTrue(h.summaryRequests.isEmpty())
            h.settings=h.settings.copy(autoSpeak=true,apiKey="fixture-audio-key",voice="stella")
            h.workerRelease.countDown()
            val expected="语音摘要：文件已保存，原件核对完成。"
            h.await {
                h.owner.wake()
                h.savedDeliveries().any { it.content == h.input && it.speech == expected && it.id in h.playedIds }
            }
            val delivery = h.savedDeliveries().single { it.content == h.input }
            val saved=h.store.messages().single { it.role=="user" }
            assertEquals(HistoryRepository.VoiceSubmission(captureId,"0".repeat(64)).messageId,saved.id.value)
            assertEquals(original,saved.content)
            assertEquals(h.input,File(h.workspace,"result.txt").readText())
            val request=h.summaryRequests.single()
            val input=JSONObject(request.messages.single { it.role==Role.USER }.content.orEmpty())
            assertEquals(original,input.getString("用户需求"))
            assertEquals(h.input,input.getString("Chief回复"))
            assertTrue(request.tools.isEmpty())
            assertTrue(h.syntheses.joinToString("").contains("语音摘要"))
            assertEquals(1,h.playedIds.count { it == delivery.id })
            assertTrue(h.speechBytes.isNotEmpty() && h.speechBytes.all { it>0 })
            assertTrue(h.conversation.submitVoice(captureId,original,"[]"))
            h.reopen()
            h.owner.wake()
            assertEquals(1,h.store.messages().count { it.role=="user" })
            val reopened = h.savedDeliveries().single { it.content == h.input }
            assertEquals(delivery.id, reopened.id)
            assertEquals(expected, reopened.speech)
            assertEquals(1,h.playedIds.count { it == delivery.id })
            assertEquals(1,h.summaryRequests.size)
            h.snapshot("voice-result",JSONObject().put("originMessageId",saved.id.value).put("original",original)
                .put("summaryRequest",input).put("history",JSONArray(h.savedResults())).put("expected",expected)
                .put("report", reopened.content).put("speech", reopened.speech).put("deliveryId", reopened.id)
                .put("publishedSpeechIds",JSONArray(h.playedIds.filter { it == delivery.id }))
                .put("synthesis",JSONArray(h.syntheses)).put("pcmBytes",JSONArray(h.speechBytes))
                .put("summaryCalls",h.summaryRequests.size).put("originalCount",h.store.messages().count { it.role=="user" }))
        }
    }

    @Test fun unavailableSummaryStillDeliversTheOriginalResult() {
        Fixture(temporary.newFolder(), failSummary=true).use { h ->
            val original="@demo 复制原件并交回结果。"
            h.configureWorkers()
            assertTrue(h.conversation.submit(original))
            assertTrue(h.frontDone.await(10,TimeUnit.SECONDS))
            assertTrue(h.workerEntered.await(15,TimeUnit.SECONDS))
            h.workerRelease.countDown()
            h.await { h.owner.wake();h.input in h.savedResults() }
            assertEquals(1,h.summaryRequests.size)
            val delivery = h.savedDeliveries().single { it.content == h.input }
            assertEquals("source-marker 中文 42", delivery.speech)
            assertEquals(h.input,File(h.workspace,"result.txt").readText())
            h.reopen()
            val reopened = h.savedDeliveries().single { it.content == h.input }
            assertEquals(delivery.id, reopened.id)
            assertEquals(delivery.speech, reopened.speech)
            assertEquals(1,h.summaryRequests.size)
            h.snapshot("summary-fallback",JSONObject().put("summaryRequests",h.summaryRequests.size)
                .put("report",reopened.content).put("speech",reopened.speech).put("history",JSONArray(h.savedResults())))
        }
    }

    @Test fun changedOriginIsRejectedBeforeAnyTriggerOrNotificationIsRegistered() {
        Fixture(temporary.newFolder()).use { h ->
            val original = PersonalMessage(MessageId.new(), "user", "Original only", 123)
            h.store.transaction { put(original) }
            val saved = h.history.dispatchOrigin(original.id.value, original.at)
            val sourceTool = h.assistant(saved, "turn", h.access()).tools
                .single { it.spec.name == AssistantTools.SEND_REQUEST }
            val wrongProtocol = assertThrows(ToolProblem::class.java) {
                sourceTool.execute(JSONObject().put("brief", Fixture.SOURCE_BRIEF)
                    .put("orchestrator", "demo").put("message", "Legacy dispatch").toString())
            }
            assertEquals("SA-B01: SuperAgent must reject legacy direct-ticket arguments", "invalid_arguments", wrongProtocol.code)
            val reference = saved.copy(at = 124)
            val tools = h.assistant(reference, "turn", h.access()).tools
            val refused = assertThrows(CompletionException::class.java) {
                tools.single { it.spec.name == AssistantTools.SEND_REQUEST }
                    .execute(JSONObject().put("project", "demo").put("brief", Fixture.SOURCE_BRIEF).toString())
            }
            val actual = h.owner.read("demo")
            assertEquals(0, actual.getJSONArray("triggers").length())
            assertEquals(0, actual.getInt("waiting_total"))
            assertEquals("opaque-old-ticket-data", h.legacy.readText())
            assertTrue(h.savedResults().isEmpty())
            h.snapshot("refused", actual)
            h.snapshot("refused-proof", JSONObject().put("failure", refused.cause?.javaClass?.simpleName)
                .put("results", JSONArray(h.savedResults())))
        }
    }

    @Test fun manualStopFencesTheStillRunningModelBeforeItsToolCanWrite() {
        Fixture(temporary.newFolder()).use { h ->
            h.configureWorkers()
            assertTrue(h.conversation.submit("@demo 请复制 input.txt 到 result.txt。"))
            assertTrue(h.frontDone.await(10, TimeUnit.SECONDS))
            assertTrue(h.workerEntered.await(15, TimeUnit.SECONDS))
            val ticket = h.owner.read("demo").getJSONArray("tickets").getJSONObject(0).getString("ticket_id")
            assertThrows(IllegalArgumentException::class.java) { h.owner.change("demo", ticket, "cancel", "stale-binding") }
            assertFalse(h.owner.read("demo").getJSONArray("tickets").getJSONObject(0).has("ended"))
            h.owner.change("demo", ticket, "cancel")
            val stopping = h.owner.read("demo")
            assertEquals("human", stopping.getJSONArray("tickets").getJSONObject(0).getJSONObject("ended").getString("by"))
            assertTrue(stopping.getJSONArray("tickets").getJSONObject(0).getJSONObject("worker").getBoolean("running"))
            h.snapshot("stopping", stopping)
            h.workerRelease.countDown()
            h.await { !h.owner.read("demo").getJSONArray("tickets").getJSONObject(0).getJSONObject("worker").getBoolean("running") }
            assertFalse(File(h.workspace, "result.txt").exists())
            assertFalse(File(h.workspace, "executions.log").exists())
            h.reopen()
            val reopened = h.owner.read("demo")
            assertEquals("human", reopened.getJSONArray("tickets").getJSONObject(0).getJSONObject("ended").getString("by"))
            assertFalse(File(h.workspace, "executions.log").exists())
            h.snapshot("stopped-reopened", reopened)
        }
    }

    @Test fun unbindingAndRebindingChangesTheGenerationWhileOrdinaryReopenKeepsIt() {
        Fixture(temporary.newFolder()).use { h ->
            val first = h.owner.scope("demo")
            h.owner.refresh()
            h.reopen()
            val reopened = h.owner.scope("demo")
            assertEquals(first, reopened)
            val original = h.settings.agentDirectories
            h.settings = h.settings.copy(agentDirectories = original.map { it.copy(writable = false) })
            h.owner.refresh()
            val changed = h.owner.scope("demo")
            assertNotEquals(first, changed)
            h.settings = h.settings.copy(agentDirectories = emptyList())
            h.owner.refresh()
            val unbound = h.owner.scope("demo")
            assertEquals("", unbound)
            h.settings = h.settings.copy(agentDirectories = original)
            h.owner.refresh()
            val next = h.owner.scope("demo")
            assertNotEquals(first, next)
            assertNotEquals(changed, next)
            assertEquals("opaque-old-ticket-data", h.legacy.readText())
            h.snapshot("bindings", JSONObject().put("first", first).put("reopened", reopened).put("changed", changed)
                .put("unbound", unbound).put("rebound", next).put("legacy", h.legacy.readText()))
        }
    }

    @Test fun backendShutdownWaitsForActualModelExitBeforeReturningAndRejectsLateTools() {
        // Windows TerminateProcess bypasses hooks; request System.exit there.
        // POSIX exercises the actual termination signal delivered by Process.destroy.
        val root = temporary.newFolder("shutdown-process")
        val paths = linkedSetOf<String>().apply { addAll(System.getProperty("java.class.path").split(File.pathSeparator)) }
        var loader: ClassLoader? = javaClass.classLoader
        while (loader != null) {
            if (loader is URLClassLoader) loader.urLs.filter { it.protocol == "file" }.mapTo(paths) { File(it.toURI()).path }
            loader = loader.parent
        }
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-cp", paths.joinToString(File.pathSeparator),
            javaClass.name, root.path).redirectErrorStream(true).redirectOutput(File(root, "child.log")).start()
        fun until(test: () -> Boolean) {
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (System.nanoTime() < limit && !test()) {
                check(process.isAlive) { "Shutdown child exited early: " + File(root, "child.log").readText() }; Thread.sleep(20)
            }
            check(test()) { "Shutdown child timed out: " + File(root, "child.log").readText() }
        }
        try {
            until { File(root, "model-entered").isFile }
            if (System.getProperty("os.name").startsWith("Windows")) File(root, "request-exit").writeText("exit")
            else process.destroy()
            until { File(root, "shutdown-started").isFile }
            until { File(root, "model-cancelled").isFile }
            val whileHeld = JSONObject().put("alive", process.isAlive).put("closedReceipt", File(root, "shutdown-closed").exists())
                .put("resultFile", File(root, "workspace/result.txt").exists()).put("cancellation", File(root, "model-cancelled").readText())
            assertTrue(whileHeld.getBoolean("alive"));assertFalse(whileHeld.getBoolean("closedReceipt"))
            File(root, "release-model").writeText("release")
            assertTrue(process.waitFor(20, TimeUnit.SECONDS))
            assertEquals("closed", File(root, "shutdown-closed").readText())
            assertFalse(File(root, "workspace/result.txt").exists())
            assertFalse(File(root, "workspace/executions.log").exists())
            val observed = JSONObject().put("held", whileHeld).put("aliveAfter", process.isAlive)
                .put("closedReceipt", File(root, "shutdown-closed").readText())
                .put("resultFile", File(root, "workspace/result.txt").exists())
                .put("executionsFile", File(root, "workspace/executions.log").exists())
            System.getProperty("desktopSuperAgentEvidence")?.let { out ->
                File(out).mkdirs()
                File(out, "shutdown.json").writeText(observed.toString(2))
            }
        } finally {
            File(root, "release-model").writeText("release")
            if (process.isAlive) process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val root = File(args.single())
            WorkflowPolicy.useConfig(File(root, "policy").apply { mkdirs() })
            val fixture = Fixture(root, holdForShutdown = true)
            installDesktopShutdown({ File(root, "shutdown-started").writeText("stopping") }, {
                fixture.close();File(root, "shutdown-closed").writeText("closed")
            })
            fixture.configureWorkers()
            check(fixture.conversation.submit("@demo 请复制 input.txt 到 result.txt。"))
            while (!File(root, "request-exit").isFile) Thread.sleep(20)
            kotlin.system.exitProcess(0)
        }
    }

    @Test fun failedOwnerCloseCanRetryTheRetainedRuntimeWithoutRepeatingWork() {
        Fixture(temporary.newFolder(), failWorkerClose = true).use { h ->
            h.configureWorkers();h.workerRelease.countDown()
            assertTrue(h.conversation.submit("@demo 请复制 input.txt 到 result.txt。"))
            assertTrue(h.cleanupAttempted.await(20, TimeUnit.SECONDS))
            h.await { val view=h.owner.read("demo")
                !view.getJSONObject("master").getBoolean("running") && view.getInt("waiting_total")==0 &&
                    h.input in h.savedResults() }
            try {
                val firstFailure=assertThrows(CompletionException::class.java) { h.owner.close() }
                val firstReleased=h.modelReleased.get()
                assertFalse(firstReleased)
                val first = h.closeCalls.get()
                val secondFailure=assertThrows(CompletionException::class.java) { h.owner.close() }
                val second=h.closeCalls.get()
                assertTrue("Repeated shutdown must retry the retained resource", h.closeCalls.get() > first)
                val secondReleased=h.modelReleased.get()
                assertFalse(secondReleased)
                h.allowModelClose.set(true)
                h.owner.close()
                assertTrue(h.modelReleased.get())
                val before = h.requests.size
                h.reopen()
                h.owner.read("demo")
                assertEquals(listOf("run"), File(h.workspace, "executions.log").readLines())
                assertEquals(before, h.requests.size)
                h.snapshot("close-retry", JSONObject().put("firstCloseCalls",first).put("secondCloseCalls",second)
                    .put("firstReleased",firstReleased).put("secondReleased",secondReleased)
                    .put("firstFailure",firstFailure.cause?.javaClass?.simpleName).put("secondFailure",secondFailure.cause?.javaClass?.simpleName)
                    .put("closeCalls",h.closeCalls.get())
                    .put("released",h.modelReleased.get()).put("executions",JSONArray(File(h.workspace,"executions.log").readLines()))
                    .put("requestsBeforeReopen",before).put("requestsAfterReopen",h.requests.size))
            } finally { h.allowModelClose.set(true) }
        }
    }

    @Test fun aSlowOldSettingsReadCannotOverwriteANewerWorkspaceAuthorization() {
        val oldSnapshot = CountDownLatch(1)
        val releaseOldRead = CountDownLatch(1)
        val newSnapshot = CountDownLatch(1)
        Fixture(temporary.newFolder(), workspaceSettingsRead = { snapshot ->
            when (Thread.currentThread().name) {
                "old-binding-read" -> {
                    oldSnapshot.countDown()
                    check(releaseOldRead.await(10, TimeUnit.SECONDS))
                }
                "new-binding-read" -> newSnapshot.countDown()
            }
            snapshot
        }).use { h ->
            val original = h.owner.scope("demo")
            assertTrue(original.isNotBlank())
            val oldReader = Executors.newSingleThreadExecutor { Thread(it, "old-binding-read") }
            val newReader = Executors.newSingleThreadExecutor { Thread(it, "new-binding-read") }
            try {
                val old = oldReader.submit<String> { h.owner.scope("demo") }
                assertTrue(oldSnapshot.await(5, TimeUnit.SECONDS))
                h.settings = h.settings.copy(agentDirectories = h.settings.agentDirectories.map { it.copy(writable = false) })
                val next = newReader.submit<String> { h.owner.scope("demo") }
                if (newSnapshot.await(1, TimeUnit.SECONDS)) next.get(5, TimeUnit.SECONDS)
                releaseOldRead.countDown()
                assertEquals("DBI03: a delayed read created a second old authorization", original, old.get(5, TimeUnit.SECONDS))
                val rotated = next.get(5, TimeUnit.SECONDS)
                assertNotEquals(original, rotated)
                assertTrue(rotated.isNotBlank())
                assertEquals("DBI03: authorization changed again after both reads completed", rotated, h.owner.scope("demo"))
            } finally {
                releaseOldRead.countDown()
                oldReader.shutdown()
                newReader.shutdown()
                assertTrue(oldReader.awaitTermination(10, TimeUnit.SECONDS))
                assertTrue(newReader.awaitTermination(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun workspaceAuthorizationCanBeReadDuringAPersonalLibraryTransaction() {
        val inPersonalTransaction = CountDownLatch(1)
        val allowTransactionRead = CountDownLatch(1)
        val otherReaderInSettings = CountDownLatch(1)
        Fixture(temporary.newFolder(), workspaceSettingsRead = { settings ->
            if (Thread.currentThread().name == "workspace-binding-reader") otherReaderInSettings.countDown()
            settings
        }).use { h ->
            val original = h.owner.scope("demo")
            assertTrue(original.isNotBlank())
            val personal = Executors.newSingleThreadExecutor()
            val other = Executors.newSingleThreadExecutor { Thread(it, "workspace-binding-reader") }
            try {
                val nested = personal.submit<String> {
                    h.store.transaction {
                        inPersonalTransaction.countDown()
                        check(allowTransactionRead.await(10, TimeUnit.SECONDS))
                        h.owner.scope("demo")
                    }
                }
                assertTrue(inPersonalTransaction.await(5, TimeUnit.SECONDS))
                val outside = other.submit<String> { h.owner.scope("demo") }
                // The old order reads settings under the registration lock and then waits for SQLite.
                otherReaderInSettings.await(1, TimeUnit.SECONDS)
                allowTransactionRead.countDown()
                assertEquals(original, nested.get(8, TimeUnit.SECONDS))
                assertEquals("DBI03: concurrent read lost the valid authorization", original, outside.get(8, TimeUnit.SECONDS))
            } finally {
                allowTransactionRead.countDown()
                personal.shutdown()
                other.shutdown()
                assertTrue(personal.awaitTermination(10, TimeUnit.SECONDS))
                assertTrue(other.awaitTermination(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun failedRetirementCannotBeHiddenByOpeningAndReadingAReplacementBinding() {
        Fixture(temporary.newFolder(), failWorkerClose = true).use { h ->
            h.configureWorkers();h.workerRelease.countDown()
            assertTrue(h.conversation.submit("@demo 请复制 input.txt 到 result.txt。"))
            assertTrue(h.cleanupAttempted.await(20,TimeUnit.SECONDS))
            h.await { val view=h.owner.read("demo")
                !view.getJSONObject("master").getBoolean("running") && view.getInt("waiting_total")==0 &&
                    h.input in h.savedResults() }
            val before = h.owner.read("demo")
            assertEquals(1, before.getInt("tickets_total"))
            val originalTicket = before.getJSONArray("tickets").getJSONObject(0)
            assertEquals("completed", originalTicket.getString("state"))
            val original=h.owner.scope("demo")
            try {
                h.settings=h.settings.copy(agentDirectories=h.settings.agentDirectories.map { it.copy(writable=false) })
                val replacement=h.owner.scope("demo");assertNotEquals(original,replacement)
                h.owner.refresh()
                val first=assertThrows(CompletionException::class.java) { h.owner.read("demo") }
                val attempts=h.closeCalls.get()
                repeat(3) { assertThrows(CompletionException::class.java) { h.owner.read("demo") } }
                val afterReads=h.closeCalls.get();val releasedBeforeClose=h.modelReleased.get()
                assertEquals(attempts,afterReads);assertFalse(releasedBeforeClose)
                val requests=h.requests.size
                h.allowModelClose.set(true);h.owner.close()
                assertTrue(h.modelReleased.get())
                h.reopen()
                val next=h.owner.read("demo")
                assertEquals(replacement, next.getString("workspaceBinding"))
                assertEquals(before.getString("workspaceIdentity"), next.getString("workspaceIdentity"))
                assertEquals(1, next.getInt("tickets_total"))
                val reopenedTicket = next.getJSONArray("tickets").getJSONObject(0)
                assertEquals(originalTicket.getString("ticket_id"), reopenedTicket.getString("ticket_id"))
                assertEquals(originalTicket.getString("state"), reopenedTicket.getString("state"))
                assertEquals(requests,h.requests.size)
                assertEquals(listOf("run"),File(h.workspace,"executions.log").readLines())
                h.snapshot("replacement-close",JSONObject().put("original",original).put("replacement",replacement)
                    .put("failure",first.cause?.javaClass?.simpleName).put("attemptsBeforeReads",attempts).put("readsRejected",3)
                    .put("attemptsAfterReads",afterReads).put("releasedBeforeClose",releasedBeforeClose)
                    .put("released",h.modelReleased.get()).put("finalCloseCalls",h.closeCalls.get())
                    .put("before",before).put("reopened",next)
                    .put("requestsBeforeReopen",requests).put("requestsAfterReopen",h.requests.size)
                    .put("executions",JSONArray(File(h.workspace,"executions.log").readLines())))
            } finally { h.allowModelClose.set(true) }
        }
    }

    @Test fun permissionChangeKeepsTheSameTasksSessionsSourceAndDeliveryHistory() {
        Fixture(temporary.newFolder()).use { h ->
            h.configureWorkers();h.workerRelease.countDown()
            assertTrue(h.conversation.submit("@demo 请复制 input.txt 到 result.txt。"))
            assertTrue(h.frontDone.await(10,TimeUnit.SECONDS))
            h.await { val view=h.owner.read("demo")
                view.getJSONArray("tickets").optJSONObject(0)?.optString("state")=="completed" &&
                    !view.getJSONObject("master").getBoolean("running") && view.getInt("waiting_total")==0 &&
                    h.input in h.savedResults() }
            val before=h.owner.read("demo")
            val oldScope=h.owner.scope("demo")
            val beforeRequests=h.requests.size
            val results=h.savedResults()
            val stateRoot=File(h.data,"native-runtime/superagent-workspaces")
            val directories=stateRoot.listFiles()!!.filter(File::isDirectory).map(File::getName).sorted()
            val original=h.store.messages().single{it.role=="user"}
            val turn=h.history.dispatchOrigin(original.id.value,original.at)
            val oldTools=h.assistant(turn,"old-turn",h.access()).tools
            val resultRef = before.getJSONArray("tickets").getJSONObject(0).getJSONObject("resultReference")
            fun readResult(tools: List<ChatTool>, ref: JSONObject): JSONObject {
                val request = JSONObject().put("project", "demo").put("reference", ref)
                return JSONObject(tools.single { it.spec.name == AssistantTools.READ_RESULT }.execute(request.toString()))
                    .getJSONObject("result")
            }
            val firstPage = readResult(oldTools, resultRef)
            val nextRef = firstPage.getJSONObject("nextReference")
            assertEquals(h.input, firstPage.getString("text") + readResult(oldTools, nextRef).getString("text"))
            h.settings=h.settings.copy(agentDirectories=h.settings.agentDirectories.map{it.copy(writable=false)})
            h.owner.refresh()
            val nextScope=h.owner.scope("demo");assertNotEquals(oldScope,nextScope)
            val after=h.owner.read("demo")
            assertEquals("A permission edit must preserve the workspace Engine, not create an empty store",
                before.getJSONArray("tickets").getJSONObject(0).getString("ticket_id"),
                after.getJSONArray("tickets").optJSONObject(0)?.optString("ticket_id"))
            assertEquals(before.getJSONObject("master").getString("id"),after.getJSONObject("master").getString("id"))
            assertEquals(before.getJSONArray("triggers").toString(),after.getJSONArray("triggers").toString())
            assertEquals(directories,stateRoot.listFiles()!!.filter(File::isDirectory).map(File::getName).sorted())
            assertThrows(Exception::class.java){oldTools.single{it.spec.name==AssistantTools.SEND_REQUEST}.execute("""{"project":"demo","brief":"请让 demo 工作区把这次用户指定的内容整理成一份完整结果。"}""")}
            assertThrows(IllegalArgumentException::class.java){h.owner.change("demo",before.getJSONArray("tickets").getJSONObject(0).getString("ticket_id"),"cancel",oldScope)}
            val currentTools=h.assistant(turn,"new-turn",h.access()).tools
            val oldRead = assertThrows(IllegalStateException::class.java) { readResult(oldTools, nextRef) }
            val wrongWorkspace = assertThrows(ToolProblem::class.java) {
                readResult(currentTools, JSONObject(nextRef.toString()).put("workspaceIdentity", "different-machine"))
            }
            val missingHarness = assertThrows(IllegalArgumentException::class.java) {
                readResult(currentTools, JSONObject(nextRef.toString()).put("harnessId", "unavailable-harness"))
            }
            val secondPage = readResult(currentTools, nextRef)
            assertEquals(firstPage.getString("revision"), secondPage.getString("revision"))
            assertEquals(h.input, firstPage.getString("text") + secondPage.getString("text"))
            val receipt=JSONObject(currentTools.single{it.spec.name==AssistantTools.SEND_REQUEST}.execute("""{"project":"demo","brief":"请让 demo 工作区把这次用户指定的内容整理成一份完整结果。"}"""))
            assertEquals("duplicate",receipt.getString("received"))
            assertEquals(results,h.savedResults());assertEquals(beforeRequests,h.requests.size)
            assertEquals(listOf("run"),File(h.workspace,"executions.log").readLines())
            h.reopen()
            val reopened=h.owner.read("demo")
            val reopenedTools = h.assistant(turn, "reopened-turn", h.access()).tools
            val reopenedPage = readResult(reopenedTools, nextRef)
            assertEquals(secondPage.getString("text"), reopenedPage.getString("text"))
            assertEquals(secondPage.getString("revision"), reopenedPage.getString("revision"))
            assertEquals(beforeRequests, h.requests.size)
            assertEquals(before.getJSONObject("master").getString("id"),reopened.getJSONObject("master").getString("id"))
            assertEquals(before.getJSONArray("tickets").getJSONObject(0).getString("ticket_id"),reopened.getJSONArray("tickets").getJSONObject(0).getString("ticket_id"))
            h.snapshot("permission-retained",JSONObject().put("before",before).put("after",after).put("reopened",reopened)
                .put("oldScope",oldScope).put("scope",nextScope).put("receipt",receipt).put("directories",JSONArray(directories))
                .put("directoriesAfter",JSONArray(stateRoot.listFiles()!!.filter(File::isDirectory).map(File::getName).sorted()))
                .put("requestsBefore",beforeRequests).put("requestsAfter",h.requests.size)
                .put("historyBefore",JSONArray(results)).put("historyAfter",JSONArray(h.savedResults()))
                .put("executions",JSONArray(File(h.workspace,"executions.log").readLines())))
            h.snapshot("result-reference", JSONObject().put("reference", resultRef).put("next", nextRef)
                .put("first", firstPage).put("second", secondPage).put("reopened", reopenedPage)
                .put("original", h.input).put("oldScope", oldScope).put("newScope", nextScope)
                .put("revoked", oldRead.message).put("wrongWorkspace", wrongWorkspace.code).put("unavailable", missingHarness.message))
        }
    }

    private class Fixture(val root: File, val holdForShutdown: Boolean = false, val failWorkerClose: Boolean = false,
                          val delegate: Boolean = false, val spokenSummary: Boolean = false,
                          val failSummary: Boolean = false, val liveGateway: ChatGateway? = null,
                          val workspaceSettingsRead: (AppSettings) -> AppSettings = { it },
                          val attentionTask: Boolean = false, val liveRoles: RoleModels? = null,
                          val personalCardTask: Boolean = false, val orcaTrial: Boolean = false,
                          val dispatchTask: Boolean = false, val liveConversation: Boolean = false,
                          val deliverableHandover: Boolean = false,
                          val largeBinaryAttachment: Boolean = false) : AutoCloseable {
        val data = File(root, "data").apply { mkdirs() }
        val config = File(root, "config").apply { mkdirs() }
        val workspace = File(root, "workspace").apply { mkdirs() }
        val other = File(root,"other-workspace")
        val legacy = File(data, "workspace-chiefs/tickets.sqlite3").apply { parentFile.mkdirs();writeText("opaque-old-ticket-data") }
        val input = "source-marker 中文 42\n" + "完整原件 ".repeat(1300) + "\nend-marker"
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val cards = CardRepository(store, File(data, "cards"))
        val history = HistoryRepository(store, File(data, "context")) { log }
        val log = DiagnosticLog(File(data, "diagnostics"), "desktop-entry-test", freeSpace = { Long.MAX_VALUE })
        private fun profile(model: String) = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi("https://fixture.invalid/v1", model, "fixture-key")))
        @Volatile var settings = AppSettings(autoSpeak = false, agentDirectories = buildList {
            if (!personalCardTask) add(AgentDirectory(workspace.path, writable = !orcaTrial && !largeBinaryAttachment,
                projectId = if (orcaTrial) "Knowledge" else "demo"))
            if(delegate)add(AgentDirectory(other.path, true, projectId = "other"))
        },
            roleModels = if (liveGateway == null)
                RoleModels(profile("front"),RoleModelProfile("deepseek",emptyMap()),RoleModelProfile("deepseek",emptyMap()))
            else requireNotNull(liveRoles) { "A live gateway requires explicit role models" })
        val requests = CopyOnWriteArrayList<ChatRequest>()
        val summaryRequests = CopyOnWriteArrayList<ChatRequest>()
        val liveToolCalls = CopyOnWriteArrayList<Pair<Int, String>>()
        val syntheses = CopyOnWriteArrayList<String>()
        val speechBytes = CopyOnWriteArrayList<Int>()
        val playedIds = CopyOnWriteArrayList<String>()
        val dispatchResults = CopyOnWriteArrayList<String>()
        val workerCalls = AtomicInteger();val shellCalls = AtomicInteger()
        private val handoverFile = if (largeBinaryAttachment) "handoff.bin" else DH_FILE
        private val handoverSha = if (largeBinaryAttachment) DH_LARGE_SHA256 else DH_SHA256
        private val handoverKind = if (largeBinaryAttachment) "attachment" else "file"
        val frontDone = CountDownLatch(1)
        val workerEntered = CountDownLatch(1);val workerRelease = CountDownLatch(1)
        val childrenEntered = CountDownLatch(2)
        val supplementSent = CountDownLatch(1)
        val closedChildSessions = CopyOnWriteArrayList<String>()
        val cleanupAttempted = CountDownLatch(1)
        val allowModelClose = AtomicBoolean(!failWorkerClose)
        val modelReleased = AtomicBoolean()
        val closeCalls = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val lock = Any()
        lateinit var conversation: Conversation
        lateinit var owner: DesktopTaskHarness
        lateinit var taskHarness: DesktopTaskHarness
        /** These cases pin the old two-layer harness on purpose; the product default is beta. */
        private val harnessId = "superagent"
        lateinit var assembly: ConversationAssembly
        private val scriptedGateway = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                requests.add(request)
                val calls = request.messages.flatMap { it.toolCalls }
                val program = request.messages.filter { it.role == Role.USER }.mapNotNull { message ->
                    runCatching { JSONObject(message.content.orEmpty()) }.getOrNull()
                }
                when (request.model) {
                    "front" -> {
                        if(request.messages.firstOrNull()?.content.orEmpty().contains("简短总结 Chief 已交付的结果")) {
                            summaryRequests.add(request)
                            if(failSummary)error("Summary provider unavailable")
                            val input=JSONObject(request.messages.single { it.role==Role.USER }.content.orEmpty())
                            reply(onEvent,if(spokenSummary)"语音摘要：文件已保存，原件核对完成。" else input.getString("Chief回复"))
                            return
                        }
                        if (liveConversation) {
                            liveConversationTurn(request, onEvent)
                            return
                        }
                        if (deliverableHandover) {
                            deliverableFront(request, onEvent)
                            return
                        }
                        if (request.messages.none { it.role == Role.TOOL }) tool(onEvent, "source", "send_request",
                            JSONObject().apply {
                                put("brief", Fixture.SOURCE_BRIEF)
                                if (!personalCardTask) put("project", if (orcaTrial) "Knowledge" else "demo")
                            })
                        else reply(onEvent, "已将原消息交给 demo。")
                    }
                    "main" -> {
                        val report = program.lastOrNull { it.optString("kind") == "worker_report" && it.optString("state") == "ready" }
                        val candidate = program.lastOrNull { it.optString("kind") == "candidate" }
                        if (report != null) {
                            val id = report.getJSONObject("ticket").getString("ticket_id")
                            if (calls.none { it.name == "orchestrator_read" }) tool(onEvent, "read-" + id, "orchestrator_read",
                                JSONObject().put("resource", "ticket/" + id + "/result").put("offset", 0).put("limit", 8000))
                            else if (calls.none { it.name == "orchestrator_reply" }) {
                                val text=if(delegate) {
                                    val raw=request.messages.last { message->message.role==Role.TOOL }.content.orEmpty()
                                    check(raw.contains("source-marker 42")) { "The orchestrator did not read the delegated result" }
                                    "已生成 delegated.txt，核对结果 source-marker 42。"
                                } else if (orcaTrial) "Orca 调查已完成，已核对工作区资料和生成的报告。"
                                else if (personalCardTask) "个人卡片已保存。"
                                else if (dispatchTask) {
                                    // The orchestrator passes on what its worker reported, as a real one does.
                                    val result = request.messages.last { message -> message.role == Role.TOOL }.content.orEmpty()
                                    if (result.contains("卡片已写成")) "卡片已写成。" else "资料已交给 personal。"
                                }
                                else "已生成 result.txt；完整原件已核对。"
                                tool(onEvent, "reply-" + id, "orchestrator_reply",
                                    JSONObject().put("purpose", "result").put("ticket_id", id).put("text", text))
                            }
                            else reply(onEvent, "Result delivered.")
                        } else if (candidate != null && calls.none { it.name == "orchestrator_route" }) {
                            tool(onEvent, "route", "orchestrator_route", JSONObject().put("decisions", JSONArray().put(JSONObject()
                                .put("kind", "accept").put("trigger_id", candidate.getString("trigger_id")).put("title", "复制原件")
                                .put("worktree_name", "copy-file").put("acknowledgement", "已收到原始需求。"))))
                        } else reply(onEvent, "Waiting for the worker.")
                    }
                    "worker" -> {
                        workerCalls.incrementAndGet()
                        if (liveConversation && request.diagnostic?.businessRefs?.optString("workspaceId") == "personal") {
                            // The card-handed work only has to end; the deterministic journey checks the
                            // request, not the card body (the live case judges that separately).
                            when {
                                calls.none { it.name == "orchestrator_report" } -> tool(onEvent, "live-personal-report",
                                    "orchestrator_report", JSONObject().put("state", "ready")
                                        .put("summary", "已按谈定的内容记成卡片。").put("deliverables", JSONArray()))
                                else -> reply(onEvent, "Finished.")
                            }
                            return
                        }
                        if (deliverableHandover) {
                            deliverableWorker(request, onEvent)
                            return
                        }
                        if (orcaTrial) {
                            when {
                                calls.none { it.name == "shell" } -> tool(onEvent, "orca-shell", "shell",
                                    JSONObject().put("command", "set -eu; test ! -e /input/large-reference.bin; " +
                                        "test -f /workspace/large-reference.bin; test ! -s /workspace/.env; test -f /work/.git/HEAD; " +
                                        "cat /workspace/orca-project.md | tee /work/orca-research.md").put("timeoutSeconds", 30))
                                calls.none { it.name == "orchestrator_report" } -> {
                                    val result = JSONObject(request.messages.last { it.role == Role.TOOL }.content.orEmpty())
                                    check(result.getInt("exit") == 0 && result.getString("output").contains("Orca release fixture")) { "The Orca fixture command failed: $result" }
                                    tool(onEvent, "orca-report", "orchestrator_report", JSONObject()
                                        .put("state", "ready").put("summary", result.getString("output")).put("deliverables", JSONArray()))
                                }
                                else -> reply(onEvent, "Finished.")
                            }
                            return
                        }
                        if (dispatchTask) {
                            val names = request.tools.map { it.name }
                            val inPersonal = request.tools.single { it.name == "send_request" }.parameters
                                .single { it.name == "project" }.choices.contains("demo")
                            when {
                                !inPersonal && calls.none { it.name == "send_request" } -> {
                                    check("send_request" in names) { "demo cannot dispatch work: $names" }
                                    tool(onEvent, "dispatch", "send_request", JSONObject().put("project", "personal")
                                        .put("brief", "把这次交接验收的材料整理成一张卡片，写明核对结论，并把正文作为附件附上。")
                                        .put("attachments", JSONArray().put(JSONObject()
                                            .put("name", "交接验收.txt").put("text", "dispatch-proof 正文"))))
                                }
                                inPersonal && calls.none { it.name == "shell" } -> {
                                    check("shell" in names) { "personal cannot read requested material with the shell: $names" }
                                    tool(onEvent, "read-input", "shell", JSONObject()
                                        .put("command", "set -eu; sha256sum /input/交接验收.txt | cut -d' ' -f1; cat /input/交接验收.txt")
                                        .put("timeoutSeconds", 30))
                                }
                                inPersonal && calls.none { it.name == "card" } -> {
                                    val shell = JSONObject(request.messages.last { it.role == Role.TOOL }.content.orEmpty())
                                    check(shell.getInt("exit") == 0) { "personal did not read the attachment: $shell" }
                                    val output = shell.getString("output")
                                    val expected = MessageDigest.getInstance("SHA-256")
                                        .digest("dispatch-proof 正文".toByteArray(Charsets.UTF_8))
                                        .joinToString("") { "%02x".format(it) }
                                    check(output.contains(expected)) {
                                        "attachment bytes differ from what was sent: $output"
                                    }
                                    check(output.contains("dispatch-proof 正文")) {
                                        "personal did not receive the attachment: $output"
                                    }
                                    tool(onEvent, "write", "card", JSONObject().put("card", "实验室/交接验收")
                                        .put("do", JSONObject().put("create", "<p>dispatch-proof 正文</p>")))
                                }
                                calls.none { it.name == "orchestrator_report" } -> {
                                    dispatchResults.add((if (inPersonal) "personal: " else "demo: ") +
                                        request.messages.last { it.role == Role.TOOL }.content.orEmpty())
                                    tool(onEvent, "report", "orchestrator_report", JSONObject().put("state", "ready")
                                        .put("summary", if (inPersonal) "卡片已写成。" else "资料已交给 personal。")
                                        // Each workspace declares only what it made itself: personal the card, demo nothing.
                                        .put("deliverables", if (inPersonal) JSONArray().put(JSONObject().put("kind", "card").put("name", "实验室/交接验收")) else JSONArray()))
                                }
                                else -> reply(onEvent, "Finished.")
                            }
                            return
                        }
                        if (personalCardTask) {
                            when {
                                calls.none { it.name == "card" } -> tool(onEvent, "edit", "card",
                                    JSONObject().put("card", "默认工作区验收").put("do", JSONObject().put("create", "<p>personal-edit-proof</p>")))
                                calls.none { it.name == "orchestrator_report" } -> tool(onEvent, "report", "orchestrator_report",
                                    JSONObject().put("state", "ready").put("summary", "个人卡片已保存。")
                                        .put("deliverables", JSONArray().put(JSONObject().put("kind", "card").put("name", "默认工作区验收"))))
                                else -> reply(onEvent, "Finished.")
                            }
                            return
                        }
                        if (attentionTask) {
                            val answered = request.messages.any { it.content.orEmpty().contains("只核对首行") }
                            val id = if (answered) "attention-ready" else "attention-ask"
                            if (calls.any { it.id == id }) reply(onEvent, "Recorded.")
                            else if (answered) tool(onEvent, id, "orchestrator_report",
                                JSONObject().put("state", "ready").put("summary", "已按回答核对首行。").put("deliverables", JSONArray()))
                            else tool(onEvent, id, "orchestrator_report",
                                JSONObject().put("state", "progress").put("summary", "等待核对范围").put("human_action", "请提供核对范围。"))
                            return
                        }
                        if (delegate) {
                            delegatedWorker(request,onEvent)
                            return
                        }
                        if (calls.none { it.name == "shell" }) {
                            workerEntered.countDown()
                            if (holdForShutdown) {
                                File(root, "model-entered").writeText("entered")
                                while (!File(root, "release-model").isFile) {
                                    if (request.cancellation.isCancelled) File(root, "model-cancelled").writeText("cancelled")
                                    try { Thread.sleep(20) } catch (_: InterruptedException) { /* deliberately uncooperative transport */ }
                                }
                            } else if (liveConversation) check(workerRelease.await(120, TimeUnit.SECONDS)) { "The test never released the worker (120 s)" }
                            else check(workerRelease.await(20, TimeUnit.SECONDS)) { "The test never released the worker (20 s): it is waiting on an earlier step" }
                            shellCalls.incrementAndGet()
                            tool(onEvent, "copy", "shell", JSONObject().put("command",
                                "set -eu; cat /workspace/input.txt | tee /workspace/result.txt; printf 'run\\n' >> /workspace/executions.log").put("timeoutSeconds", 30))
                        } else if (calls.none { it.name == "orchestrator_report" }) {
                            val copied = request.messages.last { it.role == Role.TOOL }.content.orEmpty()
                            val actual = JSONObject(copied)
                            check(actual.getInt("exit") == 0 && !actual.getBoolean("truncated")) { "Real Shell did not complete" }
                            val output = actual.getString("output")
                            check(output.contains("end-marker")) { "Real Shell output was not complete" }
                            tool(onEvent, "report", "orchestrator_report", JSONObject().put("state", "ready").put("summary", output)
                                // The copied text is the whole answer here, so nothing else is declared; these cases compare it byte for byte.
                                .put("deliverables", JSONArray()))
                        } else reply(onEvent, "Finished.")
                    }
                    else -> error("Unexpected selected model: " + request.model)
                }
            }
        }
        private val responseGateway = liveGateway ?: object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                if (request.model != "front" || request.tools.none { it.name == "submit_reply" }) {
                    scriptedGateway.stream(request, onEvent)
                    return
                }
                val events = mutableListOf<ChatStreamEvent>()
                scriptedGateway.stream(request) { events += it }
                val text = events.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text }
                if (events.any { it is ChatStreamEvent.ToolCallDelta } || text.isBlank()) {
                    events.forEach(onEvent)
                } else {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, "submit-" + java.util.UUID.randomUUID(),
                        "submit_reply", JSONObject().put("summary", text).put("spoken", text).toString()))
                    onEvent(ChatStreamEvent.Finished("tool_calls"))
                    onEvent(ChatStreamEvent.Done)
                }
            }
        }
        private val gateway = object : ModelSessionGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) =
                responseGateway.stream(request,onEvent)
            override fun openModelSession(request: ChatRequest): ModelSession {
                val selected = responseGateway.openModelSession(request)
                val child=request.diagnostic?.businessRefs?.optString("sessionId").orEmpty()
                if(delegate && child.startsWith("subagent-"))return object : ModelSession by selected {
                    override fun close() { selected.close();closedChildSessions.add(child) }
                }
                if (!failWorkerClose || request.model != "worker") return selected
                return object : ModelSession by selected {
                    override fun close() {
                        closeCalls.incrementAndGet();cleanupAttempted.countDown()
                        if (!allowModelClose.get()) throw ModelFailure(ModelFailureKind.CLEANUP_FAILED,"Held fixture model resource")
                        selected.close();modelReleased.set(true)
                    }
                }
            }
        }
        init {
            File(workspace, "input.txt").writeText(input)
            File(workspace, "AGENTS.md").writeText(if(liveGateway==null)
                "Entry repository instruction: copy only the named input and report the real output."
                else "Use this workspace's input.txt and the output explicitly requested by the user. Report the values read from the actual file.")
            if(delegate) { other.mkdirs();File(other,"input.txt").writeText("wrong-workspace 9001\n") }
            val settingsGateway = object : SettingsGateway { override fun load() = settings }
            val events = object : EventSink {
                override fun emit(event: NativeEvent) {
                    if (event is NativeEvent.ChatDone) frontDone.countDown()
                    if (event is NativeEvent.TtsDone) playedIds.add(event.id)
                }
            }
            val cache = TtsCache(File(data, "tts"))
            val audio = object : AudioGateway {
                override fun transcribe(apiKey: String, wav: ByteArray): String = error("No ASR fixture")
                override fun synthesize(apiKey: String, text: String, voice: String): ByteArray {
                    check(spokenSummary) { "Auto speech is disabled in this fixture" }
                    syntheses.add(text)
                    return ByteArray(2400) { (it % 32).toByte() }
                }
            }
            val output = object : SpeechOutput {
                private var token=0L
                private var started: (()->Unit)? = null
                private var finished: (()->Unit)? = null
                @Synchronized override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
                    check(spokenSummary) { "Speech was started although this fixture has automatic reading switched off" }
                    started=onStart;finished=onDone
                    return ++token
                }
                override suspend fun send(pcm: ByteArray, token: Long): Boolean {
                    val start=synchronized(this) {
                        if(token!=this.token)return false
                        speechBytes.add(pcm.size)
                        started.also { started=null }
                    }
                    start?.invoke()
                    return true
                }
                override fun finish(token: Long) {
                    val done=synchronized(this) { if(token==this.token) finished.also { finished=null } else null }
                    done?.invoke()
                }
                @Synchronized override fun stop() { token++;started=null;finished=null }
            }
            val speech = SpeechController(settingsGateway, ReplyStreamer(TtsSynthesizer(audio, cache), output, scope), cache, events)
            assembly = ConversationAssembly(
                harnessId = harnessId,
                data = data,
                settings = settingsGateway,
                history = history,
                cards = cards,
                prompts = com.mindtravel.reduction.plugin.skill.PromptPack,
                gateway = gateway,
                emitter = events,
                speech = speech,
                say = {},
                scope = scope,
                today = { "2026-12-01" },
                services = { conversation, history ->
                    DesktopHarnessServices(
                        data, config, { workspaceSettingsRead(settings) }, lock, store, cards, desktopPublicPrivacy(),
                        gateway, CardSources(File(config, "mounts.json")), log, conversation, history,
                        object : DesktopPeerAuthority {
                            override fun current(): String? = null
                            override fun <T> withCurrent(action: (String?) -> T): T = action(null)
                        }, {}, DesktopRuntime.company, IntegrationConfig(File(config, "integrations.json"), { it }, { it }),
                        localToolPlugins(), {},
                    )
                },
                cardsThroughWorkspace = personalCardTask,
            )
            openOwner()
            conversation = assembly.conversation
            conversation.onWorkspaceDeliveryReady = { owner.wake() }
            if(spokenSummary) conversation.onWorkspaceDelivery = { id,text -> speech.autoReadIfIdle(id,text,conversation.diagnosticContextForMessage(id)) }
            owner.refresh()
        }
        private fun delegatedWorker(request: ChatRequest, emit: (ChatStreamEvent)->Unit) {
            val calls=request.messages.flatMap { it.toolCalls }
            if(request.tools.none { it.name=="orchestrator_report" }) {
                val method=request.messages.any { it.content.orEmpty().contains("Extract the first field from the first row of input.txt.") }
                if(calls.none { it.name=="shell" }) {
                    childrenEntered.countDown()
                    check(workerRelease.await(20,TimeUnit.SECONDS)) { "The test never released the delegated worker (20 s)" }
                    val command=if(method) "set -o pipefail; head -n1 /workspace/input.txt | cut -d ' ' -f 1 | tee /work/method.txt"
                        else "set -o pipefail; head -n1 /workspace/input.txt | rev | cut -d ' ' -f 1 | rev | tee /work/score.txt"
                    tool(emit,"child-shell","shell",JSONObject().put("command",command))
                } else {
                    val result=JSONObject(request.messages.last { it.role==Role.TOOL }.content.orEmpty())
                    check(result.getInt("exit")==0) { "SA04: child Shell failed: $result" }
                    reply(emit,result.getString("output").trim())
                }
                return
            }
            if(calls.none { it.name=="subagent" }) {
                listOf("Extract the first field from the first row of input.txt.","Cross-check the final numeric field of the first row of input.txt.")
                    .forEachIndexed { index, task ->
                        emit(ChatStreamEvent.ToolCallDelta(index,"delegate-$index","subagent",JSONObject().put("task",task).toString()))
                    }
                emit(ChatStreamEvent.Finished("tool_calls"));emit(ChatStreamEvent.Done)
            } else if(calls.none { it.name=="send_message" }) {
                check(childrenEntered.await(15,TimeUnit.SECONDS)) { "SA03 requires both child turns to be running" }
                val first=request.messages.single { it.role==Role.TOOL && it.toolCallId=="delegate-0" }
                val agent=JSONObject(first.content.orEmpty()).getString("agent_id")
                tool(emit,"supplement","send_message",JSONObject().put("agent_id",agent).put("message","Confirm that you use the first row only."))
            } else if(calls.count { it.name=="subagent" }==2 && calls.none { it.name=="shell" } &&
                request.messages.count { it.role==Role.USER && it.content.orEmpty().startsWith("Subagent ") }==2) {
                tool(emit,"combine","shell",JSONObject().put("command",
                    "set -e -o pipefail; sleep 6; paste -d ' ' /work/method.txt /work/score.txt | tee /workspace/delegated.txt"))
            } else if(calls.none { it.name=="orchestrator_report" }) {
                val ended=request.messages.lastOrNull { it.role==Role.USER && it.content.orEmpty().startsWith("Shell job ") }
                if(ended==null) reply(emit,"Waiting for the delegated work.")
                else {
                    val view=JSONObject(ended.content.orEmpty().substringAfter('\n'))
                    val output=view.getJSONObject("result").getString("output")
                    snapshot("delegated-job-model-input",view)
                    check(view.getString("status")=="completed" && output=="source-marker 42\n") {
                        "SJ05: parent observed invalid job result $view"
                    }
                    tool(emit,"delegated-report","orchestrator_report",JSONObject().put("state","ready").put("summary",output).put("deliverables",JSONArray()))
                }
            } else reply(emit,"Finished.")
            if(request.messages.any { it.role==Role.TOOL && it.toolCallId=="supplement" && it.content.orEmpty().contains("\"status\":\"running\"") })
                supplementSent.countDown()
        }
        fun openOwner() {
            taskHarness = assembly.open()
            owner = taskHarness
        }
        fun access() = assembly.assistantAccess()
        fun assistant(origin: com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin?, turn: String, access: AssistantWorkspaceAccess) =
            taskHarness.bindAssistant(origin, turn, access, SuperAgentConversationDelivery.DESKTOP)
        private fun localToolPlugins() = object : CompanyToolPlugins {
            override val packages = com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages(config)
            override fun permits(tool: String) = true
            override fun registerNativeTools(catalog: com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog) = Unit
        }
        fun configureWorkers() { synchronized(lock) { settings = settings.copy(roleModels = RoleModels(profile("front"), profile("main"), profile("worker"))); owner.refresh() } }
        fun reopen() { owner.close(); openOwner(); owner.refresh() }
        private fun deliverableFront(request: ChatRequest, emit: (ChatStreamEvent) -> Unit) {
            val user=request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
            val calls=request.messages.flatMap { it.toolCalls }
            fun sentTo(project: String)=calls.any { it.name == "send_request" &&
                runCatching { JSONObject(it.arguments).optString("project") }.getOrNull() == project }
            if (user == DH_SEED) {
                if (!sentTo("demo")) tool(emit, "dh-seed", "send_request", JSONObject()
                    .put("project", "demo").put("brief", DH_WORK_BRIEF))
                else reply(emit, "已让 demo 准备要交的文件。")
                return
            }
            if (user == DH_HANDOVER) {
                if (sentTo("personal")) { reply(emit, "已把 demo 交付的文件交给 personal。"); return }
                val last=request.messages.lastOrNull { it.role == Role.TOOL }?.content.orEmpty()
                when (calls.count { it.name == "read_result" }) {
                    0 -> tool(emit, "dh-read-tickets", "read_result", JSONObject().put("project", "demo"))
                    1 -> {
                        val ticket=JSONObject(last).getJSONObject("result").getJSONArray("tickets").getJSONObject(0)
                        tool(emit, "dh-read-deliverables", "read_result", JSONObject().put("project", "demo")
                            .put("reference", ticket.getJSONObject("resultReference")))
                    }
                    else -> {
                        val deliverable=JSONObject(last).getJSONObject("result").getJSONArray("deliverables").getJSONObject(0)
                        tool(emit, "dh-send", "send_request", JSONObject().put("project", "personal")
                            .put("brief", DH_HANDOVER_BRIEF)
                            .put("attachments", JSONArray().put(JSONObject()
                                .put("name", handoverFile).put("ref", deliverable.getJSONObject("reference")))))
                    }
                }
                return
            }
            reply(emit, "好的。")
        }
        private fun deliverableWorker(request: ChatRequest, emit: (ChatStreamEvent) -> Unit) {
            val calls=request.messages.flatMap { it.toolCalls }
            if (request.diagnostic?.businessRefs?.optString("workspaceId") == "personal") {
                when {
                    calls.none { it.name == "shell" } -> tool(emit, "dh-input", "shell", JSONObject()
                        .put("command", "set -eu; sha256sum /input/$handoverFile | cut -d' ' -f1" +
                            if (largeBinaryAttachment) "" else "; cat /input/$handoverFile")
                        .put("timeoutSeconds", 30))
                    calls.none { it.name == "orchestrator_report" } -> {
                        val output=JSONObject(request.messages.last { it.role == Role.TOOL }.content.orEmpty()).getString("output")
                        check(output.contains(handoverSha)) { "personal /input differs from the delivered file: $output" }
                        if (!largeBinaryAttachment) check(output.contains(DH_TEXT)) { "personal /input lacks the delivered bytes: $output" }
                        dispatchResults.add("personal: $output")
                        tool(emit, "dh-personal-report", "orchestrator_report", JSONObject().put("state", "ready")
                            .put("summary", "已把交来的文件放进 personal。").put("deliverables", JSONArray()))
                    }
                    else -> reply(emit, "Finished.")
                }
                return
            }
            when {
                calls.none { it.name == "shell" } -> tool(emit, "dh-write", "shell", JSONObject()
                    .put("command", if (largeBinaryAttachment)
                        "set -eu; dd if=/dev/zero of=/work/$handoverFile bs=1048576 count=3 2>/dev/null; sha256sum /work/$handoverFile"
                    else "set -eu; printf 'delivered-bytes 42 中文\\n' > /workspace/$handoverFile; sha256sum /workspace/$handoverFile")
                    .put("timeoutSeconds", 30))
                calls.none { it.name == "orchestrator_report" } -> tool(emit, "dh-report", "orchestrator_report", JSONObject()
                    .put("state", "ready").put("summary", "文件已写好。")
                    .put("deliverables", JSONArray().put(JSONObject().put("kind", handoverKind).put("name", handoverFile))))
                else -> reply(emit, "Finished.")
            }
        }
        private fun liveConversationTurn(request: ChatRequest, emit: (ChatStreamEvent) -> Unit) {
            val user = request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
            val step = when {
                "记成卡片" in user -> 4
                "卡好了吗" in user -> 5
                "报销流程" in user -> 1
                "实验室" in user -> 3
                else -> 2
            }
            val answered = request.messages.any { it.role == Role.TOOL }
            if (LIVE_SEED in user) {
                if (!answered) liveTool(emit, 0, "send_request", JSONObject().put("project", "demo")
                    .put("brief", "请核对 demo 工作区的 input.txt，把核对结果整理出来，等我确认后再交付。"))
                else reply(emit, "已交给 demo，正在核对。")
                return
            }
            when (step) {
                1 -> if (!answered) liveTool(emit, step, "read_card", JSONObject().put("card_ref", LIVE_CARD))
                    else reply(emit, "上次定的报销流程是：先填报销单，项目经理确认，月底前交发票。")
                2 -> reply(emit, when (user) {
                    LIVE_RULE_1 -> "审批人改成项目经理，这一条记下了。"
                    LIVE_RULE_2 -> "月底前交发票这条不变。"
                    else -> "超过五千元，项目经理确认后还要财务复核，记下了。"
                })
                3 -> if (!answered) liveTool(emit, step, "read_result", JSONObject().put("project", "demo"))
                    else reply(emit, "实验室那件事在做，工单已经在跑了。")
                4 -> if (!answered) liveTool(emit, step, "send_request", JSONObject().put("project", "personal")
                    .put("brief", LIVE_BRIEF)
                    .put("attachments", JSONArray().put(JSONObject().put("name", LIVE_ATTACHMENT).put("text", LIVE_SETTLED))))
                    else reply(emit, "已交给 personal 记成卡片。")
                5 -> if (!answered) liveTool(emit, step, "read_result", JSONObject().put("project", "personal"))
                    else reply(emit, "personal 那边已经记好，可以从卡片入口打开。")
            }
        }
        private fun liveTool(emit: (ChatStreamEvent) -> Unit, step: Int, name: String, args: JSONObject) {
            liveToolCalls.add(step to name)
            tool(emit, "live-$step", name, args)
        }
        fun savedResults(): List<String> = savedDeliveries().map { it.content }
        fun savedConversation(): List<HistoryRepository.Entry> {
            var saved: HistoryRepository.Snapshot? = null
            HistoryRepository(PersonalStore(JdbcLedger(File(data, "personal.sqlite3"))), File(data, "independent-context")) { null }.load { saved = it }
            return saved!!.entries
        }
        fun savedDeliveries(): List<HistoryRepository.Entry> {
            var saved: HistoryRepository.Snapshot? = null
            HistoryRepository(PersonalStore(JdbcLedger(File(data, "personal.sqlite3"))), File(data, "independent-context")) { null }.load { saved = it }
            return saved!!.entries.filter { it.id.startsWith("workspace-result-") }
        }
        fun await(timeoutSeconds: Long = 30, condition: () -> Boolean) {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (System.nanoTime() < until) { if (condition()) return; java.lang.Thread.sleep(30) }
            fail("Desktop did not settle: " + owner.read(if (orcaTrial) "Knowledge" else if (personalCardTask) "personal" else "demo"))
        }
        fun shellFailures(): JSONArray {
            val failures = log.traceIds().flatMap { trace ->
                val events = log.readTrace(trace)
                (0 until events.length()).map(events::getJSONObject)
            }.filter { it.optString("eventType") in setOf(
                "tool.exception", "shell.stop.unconfirmed", "shell.output.interrupted", "shell.sandbox.ready", "shell.exited",
            ) }.map { event ->
                val evidence = JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8))
                JSONObject().put("type", event.getString("eventType"))
                    .put("refs", event.optJSONObject("businessRefs")).put("evidence", evidence)
            }
            return JSONArray(failures)
        }
        fun snapshot(name: String, value: JSONObject) { System.getProperty("desktopSuperAgentEvidence")?.let { out ->
            File(out).mkdirs(); File(out, name + ".json").writeText(value.toString(2))
        } }
        override fun close() { workerRelease.countDown(); try { owner.close() } finally { scope.cancel(); log.close() } }
        companion object {
            const val DH_FILE = "handoff.txt"
            const val DH_TEXT = "delivered-bytes 42 中文\n"
            val DH_SHA256 = MessageDigest.getInstance("SHA-256").digest(DH_TEXT.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val DH_LARGE_SHA256 = MessageDigest.getInstance("SHA-256").digest(ByteArray(3 * 1024 * 1024))
                .joinToString("") { "%02x".format(it) }
            const val DH_SEED = "@demo 把这次要交的文件做好并报告为交付文件。"
            const val DH_HANDOVER = "把 demo 刚做好的文件放进 personal 库。"
            const val DH_WORK_BRIEF = "把用户这次要交的文件写成工作区文件夹里的 handoff.txt，内容为 delivered-bytes 42 中文，然后把它报告成交付文件。"
            const val DH_HANDOVER_BRIEF = "把 demo 工作区刚报告的文件原样交给 personal，写清楚这是一份交接文件，并把文件作为附件带上。"
            const val LIVE_CARD = "报销流程"
            const val LIVE_ATTACHMENT = "报销流程.txt"
            const val LIVE_SEED = "@demo 请核对 input.txt，等我确认再交。"
            const val LIVE_STEP_1 = "我们上次定的报销流程是怎样的"
            const val LIVE_RULE_1 = "报销单以后不用找部门主任签字，改成项目经理确认。"
            const val LIVE_RULE_2 = "发票还是月底前交，这条不变。"
            const val LIVE_RULE_3 = "超过五千元的报销，项目经理确认后还要财务复核。"
            const val LIVE_STEP_3 = "上午让实验室查的那件事现在怎样"
            const val LIVE_STEP_4 = "就按刚才说的，记成卡片"
            const val LIVE_STEP_5 = "卡好了吗"
            val LIVE_BRIEF = "把这次谈定的报销流程记成一张卡片：先填报销单；审批人由部门主任签字改为项目经理确认；" +
                "发票仍在月底前交；超过五千元的报销，项目经理确认后还要财务复核。"
            val SOURCE_BRIEF = "把 demo 工作区文件夹里的 input.txt 原样复制成 result.txt，核对两份内容一致，完成后用一句话说明结果。"
            val LIVE_SETTLED = "报销流程：先填报销单；审批改为项目经理确认；发票仍在月底前交；" +
                "超过五千元的报销，项目经理确认后还要财务复核。"
            fun tool(emit: (ChatStreamEvent) -> Unit, id: String, name: String, args: JSONObject) {
                emit(ChatStreamEvent.ToolCallDelta(0, id, name, args.toString()));emit(ChatStreamEvent.Finished("tool_calls"));emit(ChatStreamEvent.Done)
            }
            fun reply(emit: (ChatStreamEvent) -> Unit, text: String) {
                emit(ChatStreamEvent.Content(text));emit(ChatStreamEvent.Finished("stop"));emit(ChatStreamEvent.Done)
            }
        }
    }

    object LiveDelegation {
        private val base = ModelPlugins.defaultBase("deepseek")
        @JvmStatic fun main(args: Array<String>) {
            require(args.size == 2 && args[0] == "--deepseek") { "Use --deepseek <report file>" }
            val report = File(args[1]).canonicalFile
            val key = DeepSeekLiveCredential.fromEnvironment()
            val model = RoleModelProfile("deepseek", mapOf("deepseek" to
                ModelApi(base, "deepseek-flash", key)))
            val gateway = DiagnosticChatGateway(CompletionsGateway(ModelHttp(baseUrl = base).withoutRedirects()))
            val workspace = Files.createTempDirectory("reduction-deepseek-concurrency-").toFile()
            try {
                run(workspace, report, gateway, RoleModels(model, model, model))
            } finally {
                workspace.deleteRecursively()
            }
        }

        private fun run(root: File, report: File, gateway: ChatGateway, deepSeek: RoleModels) {
            WorkflowPolicy.useConfig(File(root,"policy"))
            val passed = Fixture(root,delegate=true,liveGateway=gateway,liveRoles=deepSeek).use { h->
                val prompt="请通过 Assistant 将这个需求交给 demo 工作区。demo 和 other 有同名 input.txt。只在 demo 执行。" +
                    "请在同一轮发出两个 subagent 工具调用，并行核对 demo 的 input.txt 第一行。一个用工具提取第一个字段，另一个用工具核对最后一个数字字段。" +
                    "收到两人的结果后，把两个值以一个空格连接写到 demo 的 delegated.txt，并把实际核对结果带回本对话。"
                check(h.conversation.submit(prompt)) { "Live Assistant submission was rejected" }
                val deadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(8)
                val result=File(h.workspace,"delegated.txt")
                fun hasFinalResult() = h.savedResults().any { it.contains("source-marker 42") && it.contains("delegated.txt") }
                var lastState=""
                var workspace=JSONObject()
                while(System.nanoTime()<deadline) {
                    h.owner.wake()
                    workspace=h.owner.read("demo")
                    val ticket=workspace.getJSONArray("tickets").optJSONObject(0)
                    val phase=ticket?.optString("state") ?: "unassigned"
                    if(phase!=lastState) { println("Live delegation: $phase");lastState=phase }
                    val workerState=ticket?.optJSONObject("worker")?.optJSONObject("turnStatus")?.optString("state")
                    if(phase=="person/failed" || phase=="completed" && workerState=="failed")break
                    if(phase=="completed" && workerState=="completed" && result.isFile && hasFinalResult())break
                    java.lang.Thread.sleep(1500)
                }
                val events=h.log.traceIds().flatMap { trace->
                    val events=h.log.readTrace(trace)
                    (0 until events.length()).map(events::getJSONObject)
                }
                val observed=events.filter { it.optString("eventType") in setOf("workspace.tool.started","workspace.tool.completed",
                    "workspace.model.completed_without_output","workspace.invalid_model_output") }
                val tools=observed.filter { it.optString("eventType").startsWith("workspace.tool.") }.map { event->
                    val data=JSONObject(h.log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8))
                    JSONObject().put("event",event.getString("eventType")).put("session",event.getJSONObject("businessRefs").optString("sessionId"))
                        .put("executionId",data.optString("executionId")).putOpt("call",data.optJSONObject("call"))
                        .putOpt("succeeded",data.opt("succeeded")).putOpt("result",data.opt("result"))
                }
                val launched=tools.filter { it.optJSONObject("call")?.optJSONObject("function")?.optString("name")=="subagent" }
                    .map { it.getString("executionId") }.toSet()
                val children=tools.filter { it.getString("executionId") in launched && it.optBoolean("succeeded") }
                    .mapNotNull { runCatching { JSONObject(it.getString("result")).getString("agent_id") }.getOrNull() }.toSet()
                val other=h.owner.read("other")
                val modelCalls = deepSeekCalls(h.log, events)
                val childCalls = modelCalls.filter { it.session in children && it.completed }
                val overlapNs = childCalls.maxOfOrNull { left ->
                    childCalls.filter { it.session != left.session }.maxOfOrNull { right ->
                        minOf(left.endNs, right.endNs) - maxOf(left.startNs, right.startNs)
                    } ?: 0L
                }?.coerceAtLeast(0) ?: 0L
                val resultReport = JSONObject().put("status", "failed").put("workspace",workspace)
                    .put("otherTickets",other.getInt("tickets_total")).put("results",JSONArray(h.savedResults()))
                    .put("file",if(result.isFile)result.readText() else JSONObject.NULL)
                    .put("children",JSONArray(children)).put("tools",JSONArray(tools))
                    .put("emptyCompletions",JSONArray(observed.filter { it.optString("eventType")=="workspace.model.completed_without_output" }
                        .map { it.getJSONObject("businessRefs").optString("sessionId") }))
                    .put("invalidModelOutputs",JSONArray(observed.filter { it.optString("eventType")=="workspace.invalid_model_output" }
                        .map { event ->
                            JSONObject(h.log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8))
                                .put("session",event.getJSONObject("businessRefs").optString("sessionId"))
                        })).put("modelCalls", JSONArray(modelCalls.map { it.toJson() })).put("childOverlapNs", overlapNs)
                report.parentFile.mkdirs()
                report.writeText(resultReport.toString(2))
                check(lastState=="completed" && result.isFile && result.readText().trim()=="source-marker 42") { "Live task did not produce the expected file and completion" }
                check(workspace.getJSONArray("tickets").getJSONObject(0).getJSONObject("worker").getJSONObject("turnStatus")
                    .getString("state")=="completed") { "SA05: own completed report was recorded as a failed worker turn" }
                check(children.size>=2 && children.all { id->tools.any { it.getString("session")==id && it.optBoolean("succeeded") } }) {
                    "Live Worker did not dispatch two child sessions that executed tools"
                }
                check(workspace.getInt("tickets_total") == 1 && other.getInt("tickets_total")==0 &&
                    !File(h.other,"delegated.txt").exists() && File(h.other, "input.txt").readText() == "wrong-workspace 9001\n")
                check(hasFinalResult()) { "Live result did not return to the original conversation" }
                check(modelCalls.isNotEmpty() && modelCalls.all { it.isDeepSeek(deepSeek.assistant.model()) }) {
                    "All model requests must use official DeepSeek with the selected model"
                }
                val completed = modelCalls.filter { it.completed }
                check(completed.any { it.session.isEmpty() } && completed.any { it.session.startsWith("orchestrator-") } &&
                    completed.any { it.session.startsWith("worker-") } && childCalls.map { it.session }.toSet() == children) {
                    "Assistant, orchestrator, Worker and every delegated agent need a completed DeepSeek stream"
                }
                check(overlapNs > 0) { "SA03: distinct child agents had no overlapping completed DeepSeek requests" }
                check(h.closedChildSessions.containsAll(children)) { "SA04: delegated models were not closed" }
                println("DeepSeek concurrency: ${children.size} child agents, ${TimeUnit.NANOSECONDS.toMillis(overlapNs)} ms HTTP overlap")
                resultReport
            }
            report.writeText(passed.put("status", "passed").toString(2))
            println("PASS live Assistant routing, child agents, workspace file, and original conversation")
        }

        private data class ModelCall(
            val requestId: String, val provider: String, val model: String, val url: String, val session: String,
            val startNs: Long, val endNs: Long, val status: Int, val done: Boolean
        ) {
            val completed get() = status == 200 && done && endNs > startNs
            fun isDeepSeek(expected: String): Boolean {
                val endpoint = URI(url)
                return provider == "deepseek" && model == expected &&
                    endpoint == URI(base + "/chat/completions")
            }

            fun toJson() = JSONObject().put("requestId", requestId).put("provider", provider).put("model", model)
                .put("url", url).put("session", session).put("startNs", startNs).put("endNs", endNs)
                .put("httpStatus", status).put("done", done)
        }

        private fun deepSeekCalls(log: DiagnosticLog, events: List<JSONObject>): List<ModelCall> {
            fun data(event: JSONObject) = JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            val requests = events.filter { it.optString("eventType") in
                setOf("model.request", "model.wire.request", "model.http.response", "model.http.closed") }
                .groupBy { it.getJSONObject("businessRefs").getString("requestId") }
            return requests.map { (id, rows) ->
                fun event(type: String) = rows.singleOrNull { it.getString("eventType") == type }
                val model = checkNotNull(event("model.request")) { "Missing gateway invocation for request $id" }
                val refs = model.getJSONObject("businessRefs")
                val start = event("model.wire.request")
                val close = event("model.http.closed")
                ModelCall(id, refs.getString("provider"), start?.let { data(it).getJSONObject("body").getString("model") }
                    ?: refs.getString("model"), start?.let { data(it).getString("url") }.orEmpty(), refs.optString("sessionId"),
                    start?.getLong("monotonicOffsetNs") ?: 0, close?.getLong("monotonicOffsetNs") ?: 0,
                    event("model.http.response")?.let { data(it).getInt("httpStatus") } ?: 0,
                    close?.let { data(it).getBoolean("doneObserved") } ?: false)
            }.sortedBy { it.startNs }
        }
    }
}
