package com.mindtravel.reduction.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit

/** A missing exit receipt is safe for withdrawal only with independent evidence that the attempt ended. */
internal object WindowsAttemptTermination {
    fun endedBeforeBoot(run: File, inspectBoot: (Long) -> Instant? = ::bootWithoutWorker): Boolean {
        return runCatching {
            val directory = run.toPath()
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return false
            val identities = listOf("staff", "worker").map(directory::resolve)
            val identity = identities.singleOrNull { Files.isRegularFile(it, NOFOLLOW_LINKS) } ?: return false
            if (identities.any { it != identity && !Files.notExists(it, NOFOLLOW_LINKS) }) return false
            if (listOf("staff.tmp", "worker.tmp").any { !Files.notExists(directory.resolve(it), NOFOLLOW_LINKS) }) return false
            val lines = Files.readAllLines(identity)
            if (lines.size != 2) return false
            val pid = lines[0].toLongOrNull()?.takeIf { it in 1..0xffffffffL } ?: return false
            val started = Instant.parse(lines[1])
            val boot = inspectBoot(pid) ?: return false
            boot.isAfter(started) && !boot.isAfter(Instant.now())
        }.getOrDefault(false)
    }

    fun bootWithoutWorker(pid: Long): Instant? {
        if (!DesktopRuntime.windows) return null
        require(pid in 1..0xffffffffL)
        if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) return null
        val script = """
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}os = Get-CimInstance -ClassName Win32_OperatingSystem
            ${'$'}boot = ${'$'}os.LastBootUpTime.ToUniversalTime()
            ${'$'}query = [System.Diagnostics.Eventing.Reader.EventLogQuery]::new(
                'System', [System.Diagnostics.Eventing.Reader.PathType]::LogName,
                "*[System[Provider[@Name='Microsoft-Windows-Kernel-General'] and EventID=12]]")
            ${'$'}query.ReverseDirection = ${'$'}true
            ${'$'}reader = [System.Diagnostics.Eventing.Reader.EventLogReader]::new(${'$'}query)
            try {
                ${'$'}event = ${'$'}reader.ReadEvent()
                if (${'$'}null -eq ${'$'}event) { exit 1 }
                try { ${'$'}eventBoot = ${'$'}event.TimeCreated.ToUniversalTime() }
                finally { ${'$'}event.Dispose() }
            } finally { ${'$'}reader.Dispose() }
            if ([Math]::Abs((${'$'}boot - ${'$'}eventBoot).TotalSeconds) -gt 30) { exit 1 }
            ${'$'}workers = @(Get-CimInstance -ClassName Win32_Process -Filter 'ProcessId = $pid OR ParentProcessId = $pid')
            if (${'$'}workers.Count -ne 0) { exit 1 }
            if (${'$'}eventBoot -lt ${'$'}boot) { ${'$'}boot = ${'$'}eventBoot }
            ${'$'}boot.ToString('o', [Globalization.CultureInfo]::InvariantCulture)
        """.trimIndent()
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val process = ProcessBuilder(DesktopRuntime.powershell.path, "-NoProfile", "-NonInteractive",
            "-EncodedCommand", encoded)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            process.outputStream.close()
            if (!process.waitFor(8, TimeUnit.SECONDS) || process.exitValue() != 0) return null
            return Instant.parse(process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
