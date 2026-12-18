package com.mindtravel.reduction.plugin.model.orca

import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** One refused or unconfirmed Orca command, with Orca's own error code and data. */
internal class OrcaError(val code: String, message: String, val data: JSONObject = JSONObject()) : Exception(message) {
    /** Orca could not tell whether the command took effect. */
    val unknown get() = code.endsWith("operation_unknown") || code.endsWith("outcome_unknown")
}

/** Where the Orca command line is. Looked up before every call, so a reinstall or update is picked up. */
internal object OrcaInstall {
    const val OVERRIDE = "REDUCTION_ORCA_EXE"

    fun executable(environment: Map<String, String>): File? {
        val given = environment[OVERRIDE]?.takeIf(String::isNotBlank)?.let(::File)
            ?: environment["LOCALAPPDATA"]?.takeIf(String::isNotBlank)
                ?.let { File(it, "Programs/orca/resources/bin/orca.exe") }
            ?: return null
        // orca.cmd re-parses arguments through cmd.exe; its native launcher next to it does not.
        val native = if (given.name.endsWith(".cmd", ignoreCase = true)) File(given.parentFile, "orca.exe") else given
        return native.takeIf { it.isAbsolute && it.isFile }
    }
}

/** Runs the Orca command line with `--json` and unwraps its `{ok,result|error}` envelope. */
internal class OrcaCli(private val executable: File, private val timeoutMillis: Long = 30_000) {
    fun call(arguments: List<String>, directory: File? = null, signal: CancelSignal? = null): JSONObject {
        signal?.ensureActive()
        val windows = System.getProperty("os.name").orEmpty().startsWith("Windows")
        // Java does not escape quotes inside Windows arguments; pre-quoted ones are passed through as is.
        val command = listOf(executable.path) + (arguments + "--json").map { if (windows) windowsArgument(it) else it }
        val process = ProcessBuilder(command).apply {
            if (directory != null) directory(directory)
            redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start()
        process.outputStream.close()
        val reader = FutureTask { process.inputStream.readBytes().toString(Charsets.UTF_8) }
        Thread(reader, "orca-cli").apply { isDaemon = true }.start()
        val hook = signal?.onCancel { process.destroyForcibly() }
        val output = try {
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                throw OrcaError("timeout", "Orca 命令超时")
            }
            reader.get(5, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            process.destroyForcibly(); Thread.currentThread().interrupt(); throw CancellationException("interrupted")
        } finally { hook?.close() }
        signal?.ensureActive()
        return envelope(output)
    }

    companion object {
        fun envelope(output: String): JSONObject {
            val start = output.indexOf('{'); val end = output.lastIndexOf('}')
            if (start < 0 || end < start) throw OrcaError("invalid_output", "Orca 没有返回可读的结果")
            val value = try { JSONObject(output.substring(start, end + 1)) }
                catch (_: Exception) { throw OrcaError("invalid_output", "Orca 没有返回可读的结果") }
            if (value.optBoolean("ok")) return value.optJSONObject("result") ?: JSONObject()
            val error = value.optJSONObject("error") ?: JSONObject()
            throw OrcaError(error.optString("code", "unknown_error"), error.optString("message").take(300),
                error.optJSONObject("data") ?: JSONObject())
        }

        /** Quotes one argument by the CommandLineToArgvW rules the native launcher parses with. */
        fun windowsArgument(value: String): String {
            val out = StringBuilder("\"")
            var slashes = 0
            for (c in value) {
                if (c == '\\') { slashes++; continue }
                out.append("\\".repeat(if (c == '"') slashes * 2 + 1 else slashes)).append(c)
                slashes = 0
            }
            return out.append("\\".repeat(slashes * 2)).append('"').toString()
        }
    }
}
