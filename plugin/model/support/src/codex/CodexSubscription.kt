package com.mindtravel.reduction.plugin.model.support.codex

import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Read only the managed ChatGPT identity. This grants no execution authority. */
object CodexSubscription {
    const val PROVIDER = "codex-subscription"
    enum class Status { Ready, SignedOut, WrongAuth, Unavailable }

    fun check(executable: File): Status {
        if (!executable.isAbsolute || !executable.isFile) return Status.Unavailable
        return try {
            probe(command(executable).start(), 10_000)
        } catch (_: Exception) {
            Status.Unavailable
        }
    }

    fun command(executable: File) = ProcessBuilder(
        executable.absolutePath, "app-server", "--listen", "stdio://"
    ).apply {
        directory(executable.parentFile)
        environment().keys.removeIf { it.uppercase() in setOf("CODEX_API_KEY", "OPENAI_API_KEY", "OPENAI_BASE_URL") }
        redirectError(ProcessBuilder.Redirect.DISCARD)
    }

    fun probe(process: Process, timeoutMillis: Long): Status {
        val task = FutureTask {
            process.inputStream.bufferedReader().use { input ->
                process.outputStream.bufferedWriter().use { output -> exchange(input, output) }
            }
        }
        var interrupted = false
        val result = try {
            Thread(task, "codex-account-read").apply { isDaemon = true }.start()
            task.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            interrupted = true
            Status.Unavailable
        } catch (_: Exception) {
            Status.Unavailable
        } finally {
            task.cancel(true)
            try {
                if (process.isAlive && !process.waitFor(300, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(2, TimeUnit.SECONDS)
                }
            } catch (_: InterruptedException) {
                process.destroyForcibly()
                interrupted = true
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        return if (interrupted || process.isAlive) Status.Unavailable else result
    }

    fun exchange(input: BufferedReader, output: BufferedWriter, experimental: Boolean = false): Status {
        fun send(message: String) {
            output.write(message)
            output.newLine()
            output.flush()
        }
        fun result(id: Int): JSONObject {
            repeat(32) {
                val reply = JSONObject(input.readLine() ?: error("EOF"))
                if (!reply.has("id") && reply.has("method")) return@repeat
                require(reply.get("id") == id && !reply.has("error"))
                return reply.getJSONObject("result")
            }
            error("Missing response")
        }
        return try {
            send("""{"method":"initialize","id":1,"params":{"clientInfo":{"name":"reduction","version":"1"},"capabilities":{"experimentalApi":$experimental}}}""")
            result(1)
            send("""{"method":"initialized"}""")
            send("""{"method":"account/read","id":2,"params":{"refreshToken":false}}""")
            val account = result(2).get("account")
            when {
                account === JSONObject.NULL -> Status.SignedOut
                account !is JSONObject || account.optString("type").isBlank() -> Status.Unavailable
                account.getString("type") == "chatgpt" -> Status.Ready
                else -> Status.WrongAuth
            }
        } catch (_: Exception) {
            Status.Unavailable
        }
    }
}
