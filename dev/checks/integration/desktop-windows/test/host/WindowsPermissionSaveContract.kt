package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.platform.windows.WindowsDesktopPlatform

import com.mindtravel.reduction.app.desktophost.host.DesktopCardLibrary
import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime
import com.mindtravel.reduction.app.desktophost.host.DesktopSettings
import com.mindtravel.reduction.platform.windows.WindowsAttemptTermination
import com.mindtravel.reduction.platform.windows.WindowsRunGrants



import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.UUID

/** Runs on its own fixture files. No worker is signaled and no exit receipt is fabricated. */
object WindowsPermissionSaveContract {
    @JvmStatic
    fun main(args: Array<String>) {
        val fixture = Files.createTempDirectory("reduction-windows-permission-save-").toFile()
        try {
            verify(fixture)
        } finally {
            fixture.deleteRecursively()
        }
    }

    internal fun verify(temp: File) {
        val root = File(temp, "windows-permission-save").apply { check(mkdir()) }
        val boot = Instant.now().minusSeconds(600)
        val past = boot.minusSeconds(3600)
        val current = boot.plusSeconds(60)
        val pid = 2000000000L
        fun attempt(records: File, id: Long, started: String, identity: String = "worker"): File {
            return File(records, "attempt-" + UUID.randomUUID()).apply {
                check(mkdirs())
                File(this, "folder").writeText(root.absolutePath)
                File(this, identity).writeText("$id\n$started")
            }
        }

        val shape = File(root, "shape")
        val valid = attempt(shape, pid, past.toString())
        check(WindowsAttemptTermination.endedBeforeBoot(valid) { check(it == pid); boot })
        check(!WindowsAttemptTermination.endedBeforeBoot(valid) { null }) // Process, child or unknown snapshot.
        check(!WindowsAttemptTermination.endedBeforeBoot(valid) { error("Host query unavailable") })
        check(!WindowsAttemptTermination.endedBeforeBoot(valid) { Instant.now().plusSeconds(60) })
        check(!WindowsAttemptTermination.endedBeforeBoot(attempt(shape, pid, current.toString(), "worker")) { boot })
        check(!WindowsAttemptTermination.endedBeforeBoot(attempt(shape, pid, "invalid-start-time")) {
            error("Must not probe without a valid identity")
        })
        val starting = attempt(shape, pid, past.toString())
        File(starting, "worker.tmp").writeText("")
        check(!WindowsAttemptTermination.endedBeforeBoot(starting) { error("A launch identity is still being written") })
        File(valid, "worker").writeText("$pid\n$current")
        check(!WindowsAttemptTermination.endedBeforeBoot(valid) { error("Conflicting identities") })
        println("PASS Windows restart proof preserves checks for current, live, child, unknown and incomplete identities")

        if (!DesktopRuntime.platform.execution.nativeWorkspacePaths) return
        val platform = DesktopRuntime.platform as WindowsDesktopPlatform
        val nativeBoot = checkNotNull(WindowsAttemptTermination.bootWithoutWorker(pid, platform.powershell)) { "Cannot read current Windows restart evidence" }
        val native = File(root, "native")
        val old = attempt(native, pid, nativeBoot.minusSeconds(86400).toString())
        val identity = File(old, "worker")
        val savedWorker = identity.readText()
        val ini = File(root, "config")
        val settings = DesktopSettings(ini, com.mindtravel.reduction.plugin.standard.settings.LibrarySettings(
            DesktopCardLibrary.openStore(File(root, "profile-library"))))
        val original = AppSettings(assistantName = "Fixture assistant", opencodeEnabled = true)
        val addition = AgentDirectory(File(root, "project").absolutePath, writable = false, projectId = "fixture")
        val proposed = original.copy(agentDirectories = original.agentDirectories + addition)
        settings.save(original, settings.load())
        WindowsRunGrants.update(platform, native, original, proposed) { settings.save(proposed, settings.load()) }
        check(settings.load().agentDirectories == proposed.agentDirectories)
        check(identity.readText() == savedWorker)
        check(listOf("stop", "exit", "stop-confirmed", "binding.json").none { File(old, it).exists() })

        val self = ProcessHandle.current()
        val active = attempt(native, self.pid(), self.info().startInstant().orElseThrow().toString(), "worker")
        val blocked = proposed.copy(opencodeEnabled = false)
        val before = settings.load()
        val failure = runCatching { WindowsRunGrants.update(platform, native, proposed, blocked) { settings.save(blocked, before) } }.exceptionOrNull()
        check(failure?.message == "Windows 执行器尚未确认停止")
        check(settings.load() == before)
        check(File(active, "stop").isFile && self.isAlive)
        check(!File(active, "exit").exists() && !File(active, "stop-confirmed").exists())
        println("PASS Windows settings persist a read-only binding after a proven restart, and still wait for a live worker's stop receipt")
    }
}
