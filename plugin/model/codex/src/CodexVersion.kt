package com.mindtravel.reduction.plugin.model.codex

import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.process.ChildProcesses
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import java.io.File
import java.util.concurrent.TimeUnit

/** The minimum App Server feature set used by the persistent session (dynamicTools). */
internal object CodexVersion {
    const val MINIMUM = "0.177.4"
    private val pattern = Regex("""(?:^|[^0-9])(\d+)\.(\d+)\.(\d+)(?:[^0-9]|$)""")

    private fun parts(text: String): Triple<Int, Int, Int>? {
        val match = pattern.find(text) ?: return null
        return Triple(match.groupValues[1].toIntOrNull() ?: return null,
            match.groupValues[2].toIntOrNull() ?: return null,
            match.groupValues[3].toIntOrNull() ?: return null)
    }

    private fun minimum(): Triple<Int, Int, Int> = requireNotNull(parts(MINIMUM))

    fun supported(text: String): Boolean {
        val actual = parts(text) ?: return false
        val required = minimum()
        return actual.first > required.first ||
            actual.first == required.first && actual.second > required.second ||
            actual.first == required.first && actual.second == required.second && actual.third >= required.third
    }

    private fun failure(): ModelFailure =
        ModelFailure(ModelFailureKind.UNSUPPORTED, "Codex 版本太旧，需要升级到 $MINIMUM")

    private fun cliVersion(executable: File): String? {
        val launch = ProcessBuilder(executable.absolutePath, "--version")
            .directory(executable.parentFile)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        launch.environment().keys.removeIf { it.uppercase() in setOf("CODEX_API_KEY", "OPENAI_API_KEY", "OPENAI_BASE_URL") }
        val process = try { ChildProcesses.register(launch.start()) } catch (_: Exception) { return null }
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(3, TimeUnit.SECONDS)
                return null
            }
            if (process.exitValue() != 0) return null
            return process.inputStream.bufferedReader().readText().trim().takeIf(String::isNotEmpty)
        } catch (_: Exception) {
            return null
        } finally { ChildProcesses.unregister(process) }
    }

    /** Handshake version wins when it carries a version; otherwise ask the program itself. */
    fun require(handshakeVersion: String, executable: File) {
        val version = handshakeVersion.takeIf { parts(it) != null } ?: cliVersion(executable) ?: throw failure()
        if (!supported(version)) throw failure()
    }
}
