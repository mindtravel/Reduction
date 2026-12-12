package com.mindtravel.reduction.checks.desktopwindows.host.execution

import com.mindtravel.reduction.checks.desktopwindows.support.testAgentRuns
import com.mindtravel.reduction.platform.windows.WindowsDesktopPlatform

import com.mindtravel.reduction.platform.windows.WindowsAgentLauncher
import com.mindtravel.reduction.platform.windows.WindowsRunGrants

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.harness.legacy.core.SshStaffExecutor
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRunMonitor
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.tasks.DispatchPhase
import org.json.JSONObject
import java.io.File
import java.util.UUID

private val bindingPlatform by lazy { WindowsDesktopPlatform() }

internal fun verifyStaffExecutorBinding(temp: File) {
    val project = com.mindtravel.reduction.runtime.permissions.AgentDirectory("/work/reduction", true, projectId = "reduction")
    val scope = JSONObject().put("workspace", project.path).put("write", true)
        .put("binding", com.mindtravel.reduction.runtime.permissions.directoryBinding(listOf(project)))
    val granted = com.mindtravel.reduction.runtime.config.AppSettings(agentDirectories = listOf(project), opencodeWriteEnabled = true, opencodeEnabled = true)
    check(WindowsRunGrants.permits(bindingPlatform, scope, granted))
    check(WindowsRunGrants.permits(bindingPlatform, scope, granted.copy(agentDirectories = listOf(project, project.copy(path = "/elsewhere", projectId = "other")))))
    check(!WindowsRunGrants.permits(bindingPlatform, scope, granted.copy(agentDirectories = listOf(project.copy(writable = false)))))
    check(!WindowsRunGrants.permits(bindingPlatform, scope, granted.copy(agentDirectories = listOf(project.copy(path = "/moved")))))
    check(!WindowsRunGrants.permits(bindingPlatform, scope, granted.copy(opencodeWriteEnabled = false)))
    val readLease = JSONObject(scope.toString()).put("write", false)
    check(WindowsRunGrants.permits(bindingPlatform, readLease, granted.copy(opencodeWriteEnabled = false)))
    check(!WindowsRunGrants.permits(bindingPlatform, readLease, granted.copy(opencodeEnabled = false)))
    println("PASS local worker lease follows its own binding, subtree grants and write switch")

    val original = PcProfile("first.fixture.invalid", 22, "fixture")
    val replacement = original.copy(host = "second.fixture.invalid")
    val journal = File(temp, "bound-staff.json")
    val calls = mutableListOf<Pair<PcProfile, String>>()
    var originalPin: String? = "fixture-key-a"
    val otherPin = "fixture-key-b"
    var pinnedOperations = 0

    val gateway = object : PcGateway {
        override val requiresPairedHostKey = true
        override fun pairedHostKey(profile: PcProfile) = if (profile == original) originalPin else otherPin
        override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
            cancellation: CancelSignal?): String {
            check(hostKey == pairedHostKey(profile))
            pinnedOperations++
            return answer(profile, command)
        }
        override fun send(profile: PcProfile, command: String, input: ByteArray) = answer(profile, command)
        override fun exec(profile: PcProfile, command: String) = answer(profile, command)
        override fun connect(profile: PcProfile) = error("Unexpected connection")
        override fun isConnected() = false
        override fun info(profile: PcProfile) = error("Unexpected identity probe")
        override fun publicKey() = error("Unexpected public key")
        override fun close() = Unit
        override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit) =
            error("Unexpected update watcher")

        private fun answer(profile: PcProfile, command: String): String {
            val operation = Regex("'(status|stop)'").find(command)?.groupValues?.get(1)
                ?: error("Unexpected shell operation")
            calls += profile to operation
            return when (operation) {
                "status" -> "STATE running"
                else -> "STOPPED"
            }
        }
    }

    fun executor(profile: PcProfile) = SshStaffExecutor(gateway, profile) { "fixture launcher" }
    testAgentRuns(journal).add("attempt-fixture", "project", "/fixture/project", "Inspect local fixture",
        executorRoute = executor(original).route, phase = DispatchPhase.Observed)
    val restored = testAgentRuns(journal)
    fun monitor(profile: PcProfile) = AgentRunMonitor({ executor(profile) },
        { error("Unexpected workspace script") }, restored, AgentWorkflow())
    val enabled = AppSettings(opencodeEnabled = true)
    val disabled = enabled.copy(opencodeEnabled = false)
    fun refusesRevocation(profile: PcProfile) {
        check(runCatching { monitor(profile).updatePermissions(enabled, disabled) { error("Saved revoked binding") } }.isFailure)
        check(calls.isEmpty()) { "Changed settings contacted a different executor: $calls" }
        check(!restored.find(1)!!.finished)
    }
    monitor(replacement).poll(enabled)
    refusesRevocation(replacement)
    originalPin = "replacement-host-key"
    refusesRevocation(original)
    originalPin = "fixture-key-a"
    monitor(original).poll(enabled)
    monitor(original).updatePermissions(enabled, disabled) {}
    check(calls == listOf(original to "status", original to "stop"))
    check(testAgentRuns(journal).find(1)?.outcome == AgentRuns.STOPPED)
    val saved = testAgentRuns(journal).exportSnapshot().toString()
    check(saved.contains("executorRoute") && !saved.contains(original.host) && !saved.contains("fixture-key-a"))
    originalPin = null
    check(pinnedOperations == 2)
    println("PASS Staff kept its original route across settings, SSH key changes and restart")

    val nativeFile = File(temp, "native-staff.json")
    val folder = "C:/fixture/project"
    val id = "attempt-" + UUID.randomUUID()
    fun native(name: String, result: String): WindowsAgentLauncher {
        val records = File(temp, name)
        val receipt = File(records, id).apply { mkdirs() }
        File(receipt, "folder").writeText(folder)
        File(receipt, "exit").writeText("0")
        File(receipt, "final-reply.md").writeText(result)
        return WindowsAgentLauncher(records, bindingPlatform)
    }
    val nativeOriginal = native("original-native", "original native record")
    val nativeReplacement = native("replacement-native", "unrelated native record")
    check(runCatching { nativeOriginal.checkReady() }.isFailure)
    testAgentRuns(nativeFile).add(id, "project", folder, "Inspect native receipt",
        executorRoute = nativeOriginal.route, phase = DispatchPhase.Observed)
    val nativeLedger = testAgentRuns(nativeFile)
    fun observeNative(executor: WindowsAgentLauncher) = AgentRunMonitor({ executor },
        { error("Unexpected workspace script") }, nativeLedger, AgentWorkflow()).poll(AppSettings())
    observeNative(nativeReplacement)
    check(!nativeLedger.find(1)!!.finished)
    observeNative(nativeOriginal)
    val nativeResult = testAgentRuns(nativeFile).find(1)!!
    check(nativeResult.outcome == AgentRuns.REVIEW && nativeResult.deliveryRevision == 1L)
    check("unrelated native record" !in nativeResult.result)
    check(calls == listOf(original to "status", original to "stop"))
    println("PASS Windows native receipt stayed bound to its own record store")
}
