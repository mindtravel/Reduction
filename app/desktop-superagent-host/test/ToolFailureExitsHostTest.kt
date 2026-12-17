package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.TestDesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Execution
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.platform.TestCompanyPlatform
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class ToolFailureExitsHostTest {
    @get:Rule val folder = TemporaryFolder()

    private fun tools(data: File, config: File, user: File, settings: AppSettings, store: PersonalStore,
                      log: DiagnosticLog): Pair<com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime,
                      (SessionInfo) -> com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools> {
        val platform = TestCompanyPlatform(user, sandbox = TestCompanyPlatform.processSandbox {
            ProcessBuilder("/bin/sh", "-c", "read line; printf ok").start()
        })
        val owner = DesktopSuperAgent(
            authority = DesktopHostAuthority({ settings }, Any(), TestDesktopPeerAuthority()),
            conversations = DesktopHostConversations(
                TestChatGateway { _, _ -> error("no model in this test") },
                BetaConversationRelay(conversation = { error("no conversation in this test") }),
            ),
            storage = DesktopHostStorage(data, config, store, CardRepository(store, File(data, "card-cache")),
                desktopPublicPrivacy(), CardSources(File(config, "mounts.json"))),
            diagnostics = DesktopHostDiagnostics(log, {}),
            execution = DesktopHostExecution(platform),
        )
        val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
        val host = owner.hostFor(runtime)
        return runtime to { info -> host.modelHost(runtime).tools(info, CancelSignal()) }
    }

    @Test fun subagentAndBindingFailuresUseTheSharedComponent() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val user = folder.newFolder("user")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val settings = AppSettings(agentDirectories = listOf(
            AgentDirectory(user.path, WorkspacePermission.WRITE, projectId = "demo")))
        val log = DiagnosticLog(File(data, "diagnostics"), "tool-failure-exits", freeSpace = { Long.MAX_VALUE })
        val (runtime, toolsFor) = tools(data, config, user, settings, store, log)
        try {
            val at = "2030-01-01T00:00:00.000Z"
            val execution = File(runtime.config.taskRoot, "work/sample").apply { mkdirs() }
            val ticketId = "failure-ticket"
            val assignmentId = "failure-assignment"
            val ticket = Ticket(ticketId, "Sample", "decision",
                Mandate("explicit", "version", emptyMap(), ActorRef("assistant", "person"), "scope"),
                mutableListOf(), mutableListOf(Assignment(assignmentId, "running", at)), mutableListOf(), mutableListOf(), at, at,
                Origin("source", listOf("source")), execution = Execution("sample", execution.path, ""))
            runtime.command { runtime.store.tickets.save(ticket) }.get(5, TimeUnit.SECONDS)
            TicketListStore(File(data, "native-runtime/ticket-workspaces.json"), "ticket-workspaces.json")
                .write(ticketId, listOf("demo"))
            val info = SessionInfo("worker-$ticketId", execution.path, "Sample", SessionRole.worker)
            runtime.sessions.ensure(info).get(5, TimeUnit.SECONDS)
            val tools = toolsFor(info)
            val prefix = ModelText.text("runtime/tool/failure/prefix")

            val child = tools.execute(ToolCall("child-1", "send_message",
                JSONObject().put("agent_id", "missing").put("message", "hi").toString()), "exec-child", "request")
            assertFalse(child.text, child.succeeded)
            assertEquals("permission", child.errorCode)
            assertTrue(child.text, child.text.startsWith(prefix))
            assertTrue(child.text, child.text.contains("Subagent is not available"))
            assertTrue(child.text, child.text.contains("没有执行"))

            val binding = tools.execute(ToolCall("bind-1", "shell",
                JSONObject().put("command", "printf ok").put("timeoutSeconds", "not-a-number").toString()), "exec-bind", "request")
            assertFalse(binding.text, binding.succeeded)
            assertEquals("invalid_arguments", binding.errorCode)
            assertTrue(binding.text, binding.text.startsWith(prefix))
            assertTrue(binding.text, binding.text.contains("timeoutSeconds"))
            assertTrue(binding.text, binding.text.contains("没有执行"))

            val missingField = tools.execute(ToolCall("bind-2", "job_output", "{}"), "exec-bind-2", "request")
            assertFalse(missingField.text, missingField.succeeded)
            assertEquals("invalid_arguments", missingField.errorCode)
            assertTrue(missingField.text, missingField.text.startsWith(prefix))
            assertTrue(missingField.text, missingField.text.contains("job_id"))
            assertTrue(missingField.text, missingField.text.contains("没有执行"))

            val missingJob = tools.execute(ToolCall("job-1", "job_output",
                JSONObject().put("job_id", "missing").toString()), "exec-job", "request")
            assertFalse(missingJob.text, missingJob.succeeded)
            assertEquals("permission", missingJob.errorCode)
            assertTrue(missingJob.text, missingJob.text.startsWith(prefix))
            assertTrue(missingJob.text, missingJob.text.contains("Shell job is not available"))
            assertTrue(missingJob.text, missingJob.text.contains("没有执行"))
        } finally {
            runtime.close()
        }
    }
}
