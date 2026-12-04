package com.mindtravel.reduction.platform.relaysupervisor

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * Windows lookup for the configured interface alias. `NetworkInterface.getName()` reports
 * names such as `wlan4` and `net7`, while `public-sync.json` carries the
 * `Get-NetIPAddress -InterfaceAlias` name (`WLAN`, `Tailscale`). Windows exposes that name
 * as the adapter's friendly name, and JDK 17 has no portable API for it, so this asks
 * Windows itself with the same pipeline the old supervisor used.
 *
 * No window appears: the supervisor runs under `javaw.exe` without a console, and the JDK
 * starts children of a console-less process with `CREATE_NO_WINDOW`. `-WindowStyle Hidden`
 * must stay out of the command line: with no window to hide, Windows PowerShell 5.1 exits
 * with -1 before running the command, which reads as "no address" and keeps the tunnel
 * from ever starting. The wait is bounded. `%SystemRoot%` is used instead of searching PATH. A failed or timed-out query is reported as "no address"; the supervisor's
 * cache retries it later.
 */
class WindowsSourceAddress(
    private val interfaceAlias: String,
    private val systemRoot: String?,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) : SourceAddressLookup {
    override fun sourceAddress(): String? {
        val powershell = powershellPath() ?: return null
        val process = try {
            ProcessBuilder(
                powershell.toString(),
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                preferredAddressCommand(interfaceAlias),
            )
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (_: IOException) {
            return null
        }
        return try {
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                null
            } else {
                process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                    reader.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                try {
                    process.waitFor()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            try {
                process.inputStream.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun powershellPath(): Path? {
        val root = systemRoot?.takeIf { it.isNotBlank() } ?: return null
        return Paths.get(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 15_000L

        fun preferredAddressCommand(interfaceAlias: String): String {
            val quoted = "'" + interfaceAlias.replace("'", "''") + "'"
            return "Get-NetIPAddress -AddressFamily IPv4 -InterfaceAlias $quoted | " +
                "Where-Object AddressState -eq Preferred | " +
                "Select-Object -First 1 -ExpandProperty IPAddress"
        }
    }
}
