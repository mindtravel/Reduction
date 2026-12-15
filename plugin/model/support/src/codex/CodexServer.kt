package com.mindtravel.reduction.plugin.model.support.codex

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.model.CodexSubscription
import java.io.BufferedReader
import java.io.BufferedWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Who currently owns each persistent Codex app-server process. */
object CodexProcesses {
    data class Holder(
        val pid: Long,
        val sessionId: String,
        val provider: String,
        val model: String,
        val startedAtMillis: Long,
        @Volatile var threadId: String? = null,
    )

    private val active = ConcurrentHashMap<Long, Holder>()
    fun list(): List<Holder> = active.values.sortedBy { it.pid }
    internal fun register(process: Process, model: String): Holder {
        val holder = Holder(process.pid(), "codex-" + process.pid(), CodexSubscription.PROVIDER, model,
            System.currentTimeMillis())
        active[holder.pid] = holder
        return holder
    }
    internal fun thread(pid: Long, threadId: String) { active[pid]?.threadId = threadId }
    internal fun unregister(pid: Long) { active.remove(pid) }
}

/** One app-server process whose stdout is read on its own thread so waiters can time out and cancel. */
internal class CodexServer private constructor(
    val process: Process,
    private val lines: LinkedBlockingQueue<Event>,
    private val writer: BufferedWriter,
    private val lifetime: CancelSignal,
    private val progressTimeoutMillis: Long,
    val holder: CodexProcesses.Holder,
    private val lifeHook: AutoCloseable,
) : AutoCloseable {
    private val aborted = AtomicBoolean(false)
    private sealed interface Event {
        data class Line(val text: String) : Event
        data object Eof : Event
        data object Cancelled : Event
    }

    /** Wait for the next line; only silence longer than [progressTimeoutMillis] is a failure. */
    fun readLine(): String? {
        lifetime.ensureActive()
        val event = lines.poll(progressTimeoutMillis, TimeUnit.MILLISECONDS)
            ?: throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE,
                "Codex 超过 ${progressTimeoutMillis / 1000} 秒没有响应，已停止本次等待")
        return when (event) {
            is Event.Line -> event.text
            Event.Eof -> if (aborted.get() || lifetime.isCancelled)
                throw java.util.concurrent.CancellationException("回复已取消")
            else throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 会话连接已断开")
            Event.Cancelled -> throw java.util.concurrent.CancellationException("回复已取消")
        }
    }

    fun write(json: org.json.JSONObject) {
        synchronized(writer) {
            writer.write(json.toString())
            writer.newLine()
            writer.flush()
        }
    }

    fun abort() {
        if (!aborted.compareAndSet(false, true)) return
        lines.offer(Event.Cancelled)
        if (process.isAlive) process.destroyForcibly()
    }

    fun shutdown() {
        try { lifeHook.close() } catch (_: Exception) {}
        if (process.isAlive) process.destroyForcibly()
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                throw ModelFailure(ModelFailureKind.CLEANUP_FAILED, "无法确认订阅进程已退出")
            }
        } catch (failure: ModelFailure) {
            throw failure
        } catch (failure: Exception) {
            if (process.isAlive) throw ModelFailure(ModelFailureKind.CLEANUP_FAILED, "无法确认订阅进程已退出", failure)
        } finally {
            if (!process.isAlive) {
                CodexProcesses.unregister(process.pid())
                try { writer.close() } catch (_: Exception) {}
                try { process.inputStream.close() } catch (_: Exception) {}
                try { process.outputStream.close() } catch (_: Exception) {}
            }
        }
    }

    override fun close() = shutdown()

    companion object {
        fun start(executable: java.io.File, flags: List<String>,
                  lifetime: CancelSignal, progressTimeoutMillis: Long, model: String): CodexServer {
            lifetime.ensureActive()
            val command = CodexSubscription.command(executable)
            for (flag in CodexWire.flags + flags) command.command().addAll(listOf("-c", flag))
            val process = command.start()
            val holder = CodexProcesses.register(process, model)
            val queue = LinkedBlockingQueue<Event>()
            Thread({
                try {
                    process.inputStream.bufferedReader().use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            queue.put(Event.Line(line))
                        }
                    }
                    queue.put(Event.Eof)
                } catch (_: Exception) {
                    queue.put(Event.Eof)
                }
            }, "codex-session-reader-" + process.pid()).apply { isDaemon = true }.start()
            val writer = process.outputStream.bufferedWriter()
            val lifeHook = lifetime.onCancel {
                queue.offer(Event.Cancelled)
                if (process.isAlive) process.destroyForcibly()
            }
            return CodexServer(process, queue, writer, lifetime, progressTimeoutMillis, holder, lifeHook)
        }
    }
}
