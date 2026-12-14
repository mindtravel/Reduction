package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** One attempt per local connection, owned by the request that started it and gone when it ends. */
internal class McpAccounts(
    private val command: (String, String, CancelSignal) -> String,
    private val observe: (String, String) -> Unit = { _, _ -> }
) {
    private class Attempt(val id: String, val generation: Long) {
        val signal = CancelSignal()
        val result = CompletableFuture<String>()
        @Volatile var prompting = false
        var readers = 0
        var explicit = false
    }
    private val lock = Any()
    private val active = HashMap<String, Attempt>()
    private val generations = HashMap<String, Long>()
    private val prompted = HashMap<String, Long>()
    private val interaction = AtomicLong()

    fun foreground() { interaction.set(System.nanoTime()) }
    fun generation(id: String): Long = synchronized(lock) { generations[id] ?: 0L }
    fun close() {
        val ids = synchronized(lock) { active.keys.toList() }
        ids.forEach(::invalidate)
    }
    fun invalidate(id: String) {
        synchronized(lock) {
            generations[id] = (generations[id] ?: 0L) + 1
            active.remove(id)?.let { attempt ->
                attempt.signal.cancel()
                attempt.result.complete("changed")
            }
        }
    }

    fun status(id: String): JSONObject = synchronized(lock) {
        val attempt = active[id]
        JSONObject().put("identity", "unknown").put("health", "unknown")
            .put("busy", attempt != null).put("waiting", attempt?.prompting == true)
    }

    fun action(id: String, action: String): JSONObject {
        if (action == "cancel") {
            invalidate(id)
            return status(id)
        }
        if (action == "status") return status(id)
        require(action in setOf("check", "login", "logout"))
        if (action == "logout") invalidate(id)
        val state = try {
            runAttempt(id, action, interactive = false, signal = CancelSignal()).state
        } catch (_: Exception) {
            "offline"
        }
        val identity = when (state) {
            "ready", "completed" -> "ready"
            "required" -> "required"
            "cancelled" -> "cancelled"
            "changed" -> "changed"
            else -> "unknown"
        }
        val health = when (state) {
            "offline", "failed" -> "offline"
            "ready", "completed", "required" -> "ready"
            else -> "unknown"
        }
        return JSONObject().put("identity", identity).put("health", health).put("busy", false).put("waiting", false)
    }

    fun ensure(id: String, interactive: Boolean, signal: CancelSignal): Long {
        signal.ensureActive()
        val outcome = runAttempt(id, "use", interactive, signal)
        if (generation(id) != outcome.generation) throw ToolProblem("permission", "连接已变化，请重新发起查询")
        return when (outcome.state) {
            "ready" -> outcome.generation
            "required" -> throw ToolProblem("login_required", "需要本人在桌面插件设置中登录，请勿重复调用")
            "cancelled" -> throw ToolProblem("login_cancelled", "登录已取消或超时，本次查询已结束")
            "changed" -> throw ToolProblem("permission", "账号或授权已变化，请重新确认")
            else -> throw ToolProblem("unavailable", "插件服务或浏览器无法连接，请在插件设置中检查连接")
        }
    }

    private data class Outcome(val generation: Long, val state: String)

    private fun runAttempt(id: String, action: String, interactive: Boolean, signal: CancelSignal): Outcome {
        signal.ensureActive()
        val attempt: Attempt
        val owner: Boolean
        synchronized(lock) {
            val existing = active[id]
            if (existing != null) {
                if (action == "use") existing.readers++ else existing.explicit = true
                if (existing.prompting) observe("AU07", "Pending")
                attempt = existing
                owner = false
            } else {
                val created = Attempt(id, generations[id] ?: 0L)
                if (action == "use") created.readers++ else created.explicit = true
                active[id] = created
                attempt = created
                owner = true
            }
        }
        if (!owner) return Outcome(attempt.generation, awaitShared(attempt, action, signal))
        val callerHook = signal.onCancel {
            var cancelAttempt = false
            synchronized(lock) {
                if (action == "use" && attempt.readers > 0) attempt.readers--
                if (active[id] === attempt && attempt.readers <= 0 && !attempt.explicit) {
                    active.remove(id)
                    cancelAttempt = true
                }
            }
            if (cancelAttempt) {
                attempt.signal.cancel()
                attempt.result.complete("cancelled")
            }
        }
        var state = "offline"
        try {
            state = try {
                resolve(id, action, attempt, interactive)
            } catch (_: CancellationException) {
                "cancelled"
            } catch (_: Exception) {
                "offline"
            }
        } finally {
            callerHook.close()
            synchronized(lock) {
                if (active[id] === attempt) {
                    active.remove(id)
                    attempt.result.complete(state)
                }
            }
        }
        return Outcome(attempt.generation, attempt.result.getNow(state))
    }

    private fun awaitShared(attempt: Attempt, action: String, signal: CancelSignal): String {
        val wake = CompletableFuture<String>()
        attempt.result.whenComplete { value, error ->
            if (error != null) wake.completeExceptionally(error) else wake.complete(value)
        }
        val hook = signal.onCancel {
            var cancelAttempt = false
            synchronized(lock) {
                if (action == "use" && attempt.readers > 0) attempt.readers--
                if (active[attempt.id] === attempt && attempt.readers <= 0 && !attempt.explicit) {
                    active.remove(attempt.id)
                    cancelAttempt = true
                }
            }
            if (cancelAttempt) {
                attempt.signal.cancel()
                attempt.result.complete("cancelled")
            }
            wake.complete("__cancelled")
        }
        val value = try {
            try { wake.get() } catch (error: Exception) { throw error.cause ?: error }
        } finally {
            hook.close()
        }
        if (value == "__cancelled") signal.ensureActive()
        return value
    }

    private fun resolve(id: String, action: String, attempt: Attempt, interactive: Boolean): String {
        fun run(operation: String): String {
            attempt.signal.ensureActive()
            return command(id, operation, attempt.signal)
        }
        if (action == "logout") return run("logout")
        val initial = run("check")
        if (initial == "ready") {
            observe("AU01", "Ready")
            return initial
        }
        if (initial != "required") {
            observe("AU03", "Fault")
            return initial
        }
        observe("AU02", "Needed")
        val turn = interaction.get()
        val last = synchronized(lock) { prompted[id] }
        if (action != "login" && (!interactive || turn == 0L || turn == last ||
                System.nanoTime() - turn !in 0..TimeUnit.SECONDS.toNanos(90))) {
            observe("AU05", "Paused")
            return "required"
        }
        synchronized(lock) { prompted[id] = turn }
        attempt.prompting = true
        observe("AU04", "Pending")
        val login = run("login")
        if (login == "failed" || login == "offline") {
            observe("AU06", "Fault")
            return "offline"
        }
        if (login != "completed" || attempt.signal.isCancelled) {
            observe("AU09", "End")
            return "cancelled"
        }
        observe("AU08", "Verify")
        val result = run("check")
        when (result) {
            "ready" -> observe("AU10", "Ready")
            "changed" -> observe("AU11", "End")
            "required" -> observe("AU13", "Paused")
            else -> observe("AU12", "Fault")
        }
        return result
    }
}
