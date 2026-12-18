package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticCapture
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.SandboxResult
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceFileAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A ticket that names a workspace runs in that real folder. The launch record must name the same
 * folder the sandbox is given, not the ticket's draft directory.
 */
class ShellLaunchRecordsRealDirectoryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun launchRecordNamesTheFolderTheSandboxRunsIn() {
        val draft = temporary.newFolder("ticket-draft").canonicalFile
        val repository = temporary.newFolder("repository").canonicalFile
        val ticket = temporary.newFolder("ticket-state").canonicalFile
        val grants = object : WorkspaceDirectoryGrants {
            override var agentDirectories = listOf(
                AgentDirectory(draft.path, WorkspacePermission.WRITE, projectId = "beta"),
                AgentDirectory(repository.path, WorkspacePermission.WRITE, projectId = "code"))
        }
        val paths = mapOf(draft.path to draft, repository.path to repository)
        val policy = WorkspaceFileAccess(paths::getValue, "beta", draft, { grants }, emptyList(),
            roots = { listOf(draft.toPath().toRealPath() to true, repository.toPath().toRealPath() to true) })
        val inputs = WorkspaceShellInputs(draft, policy,
            TaskOriginals(temporary.newFolder("objects"), ticket), JSONObject(), workspaces = { listOf("code") })
        val policies = mutableListOf<SandboxPolicy>()
        val sandbox = object : WorkspaceSandbox {
            override fun commandDirectory(hostDirectory: File) = hostDirectory.path
            override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) = Unit
            override fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
                             channel: SandboxCardChannel?, stillAuthorized: () -> Unit): SandboxResult {
                policies += policy
                return SandboxResult(0, "out\n", "", false, false, false, true, 4242L, listOf(4242L), false)
            }
        }
        val span = RecordingSpan()
        val bash = WorkspaceBash(sandbox, CancelSignal(), {}, emptyList(), ticket, inputs, { false },
            WorkspaceFileToolProvider.cardCommand { _, _ -> error("unused") }, workingDirectory = draft)
        bash.diagnostic = span

        val result = JSONObject(bash.executeWithOutcome(JSONObject().put("command", "pwd").toString()).text)

        val real = repository.toPath().toRealPath().toString()
        val launch = span.events.single { it.first == "shell.launch.requested" }.second
        assertNotEquals(draft.path, real)
        assertEquals(real, launch.getString("cwd"))
        assertEquals(real, launch.getString("actualWorkDirectory"))
        assertEquals(real, launch.getJSONObject("workspace").getString("path"))
        assertEquals(true, launch.getJSONObject("workspace").getBoolean("writable"))
        // The draft stays visible as the task's scratch folder.
        assertEquals(draft.path, launch.getJSONObject("work").getString("path"))
        // The record and the sandbox agree, and both match what the model is told afterwards.
        assertEquals(File(real), policies.single().cwd)
        assertEquals(real, result.getString("cwd"))
    }

    private class RecordingSpan : DiagnosticSpan {
        val events = mutableListOf<Pair<String, JSONObject>>()
        override val traceId = "trace"
        override val spanId = "span"
        override val parentSpanId: String? = null
        override val component = "test"
        override val businessRefs = JSONObject()
        override val links = JSONArray()
        override fun child(component: String, refs: JSONObject) = this
        override fun withLinks(links: JSONArray) = this
        override fun relatedTrace(traceId: String, component: String, refs: JSONObject, relation: String) = this
        override fun registerSecrets(vararg values: String) = Unit
        override fun event(type: String, data: JSONObject, outcome: String, eventId: String?, occurredAtUtc: String?): JSONObject {
            events.add(type to JSONObject(data.toString()))
            return JSONObject().put("eventType", type)
        }
        override fun prepare(type: String, data: JSONObject, outcome: String, eventId: String, occurredAtUtc: String?): JSONObject =
            JSONObject().put("eventType", type)
        override fun text(value: String, mimeType: String, name: String) = JSONObject()
        override fun json(value: Any, name: String) = JSONObject()
        override fun blob(bytes: ByteArray, mimeType: String, name: String) = JSONObject()
        override fun openTextCapture(name: String, mimeType: String) = object : DiagnosticCapture {
            override fun append(chunk: String) = Unit
            override fun interrupted(reason: String) = Unit
            override fun finish() = JSONObject()
        }
        override fun failure(type: String, error: Throwable, data: JSONObject, outcome: String): JSONObject {
            events.add(type to JSONObject(data.toString()))
            return JSONObject().put("eventType", type)
        }
    }
}
