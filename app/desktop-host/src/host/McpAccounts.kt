package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Stores the identity and connection result the MCP service reports; one running attempt per connection. */
internal class McpAccounts(
    private val command: (String, String, CancelSignal) -> JSONObject,
    private val onInvalidate: (String) -> Unit = {},
    private val observe: (String, String) -> Unit = { _, _ -> }
) {
    private class Attempt(val id: String, val generation: Long) {
        val signal = CancelSignal(); val result = CompletableFuture<JSONObject>()
        @Volatile var prompting = false; @Volatile var joined = false
        var readers = 0; var explicit = false
    }
    private val lock = Any(); private val active = HashMap<String, Attempt>()
    private val generations = HashMap<String, Long>(); private val prompted = HashMap<String, Long>()
    private val stored = HashMap<String, JSONObject>(); private val interaction = AtomicLong()

    private fun report(state: String) = JSONObject()
        .put("identity", when (state) { "ready", "completed" -> "ready"; "required" -> "required"; "cancelled" -> "cancelled"; "changed" -> "changed"; else -> "unknown" })
        .put("health", when (state) { "offline", "failed" -> "offline"; "ready", "completed", "required" -> "ready"; else -> "unknown" })
        .put("state", state)
    fun foreground() { interaction.set(System.nanoTime()) }
    fun generation(id: String) = synchronized(lock) { generations[id] ?: 0L }
    fun close() { synchronized(lock) { active.keys.toList() }.forEach(::invalidate) }
    fun invalidate(id: String) {
        synchronized(lock) {
            generations[id] = (generations[id] ?: 0L) + 1
            active.remove(id)?.let { it.signal.cancel(); it.result.complete(report("cancelled")) }
        }
        runCatching { onInvalidate(id) }
    }
    fun status(id: String): JSONObject = synchronized(lock) { val attempt = active[id]
        JSONObject((stored[id] ?: report("unknown")).toString()).put("busy", attempt != null).put("waiting", attempt?.prompting == true) }
    fun action(id: String, action: String): JSONObject {
        if (action == "cancel") { invalidate(id); return status(id) }
        if (action == "status") return status(id)
        require(action in setOf("check", "login", "logout"))
        if (action == "logout") invalidate(id)
        val reply = try { runAttempt(id, action, false, CancelSignal()).reply } catch (_: Exception) { report("offline") }
        synchronized(lock) { stored[id] = reply }
        return JSONObject(reply.toString()).put("busy", false).put("waiting", false)
    }
    fun ensure(id: String, interactive: Boolean, signal: CancelSignal): Long {
        signal.ensureActive(); val outcome = runAttempt(id, "use", interactive, signal)
        if (generation(id) != outcome.generation) throw ToolProblem("permission", "连接已变化，请重新发起查询")
        return when (outcome.reply.optString("identity")) {
            "ready" -> outcome.generation
            "required" -> throw ToolProblem("login_required", "需要本人在桌面插件设置中登录，请勿重复调用")
            "cancelled" -> throw ToolProblem("login_cancelled", "登录已取消或超时，本次查询已结束")
            "changed" -> throw ToolProblem("permission", "账号或授权已变化，请重新确认")
            else -> throw ToolProblem("unavailable", "插件服务或浏览器无法连接，请在插件设置中检查连接")
        }
    }
    private data class Outcome(val generation: Long, val reply: JSONObject)
    private fun runAttempt(id: String, action: String, interactive: Boolean, signal: CancelSignal): Outcome {
        signal.ensureActive()
        val turn = interaction.get(); val last = synchronized(lock) { prompted[id] }
        val allowed = when (action) { "login" -> true; "check", "logout" -> false
            else -> interactive && turn != 0L && turn != last && System.nanoTime() - turn in 0..TimeUnit.SECONDS.toNanos(90) }
        val operation = when (action) { "use" -> if (allowed) "login" else "check"; else -> action }
        if (allowed && operation == "login") synchronized(lock) { prompted[id] = turn }
        val attempt: Attempt; val owner: Boolean
        synchronized(lock) {
            val existing = active[id]
            if (existing != null) {
                if (action == "use") existing.readers++ else existing.explicit = true
                if (existing.prompting) existing.joined = true
                attempt = existing; owner = false
            } else {
                val created = Attempt(id, generations[id] ?: 0L)
                created.prompting = operation == "login"
                if (action == "use") created.readers++ else created.explicit = true
                active[id] = created; attempt = created; owner = true
            }
        }
        if (!owner) return Outcome(attempt.generation, awaitShared(attempt, action, signal))
        val callerHook = signal.onCancel {
            var cancelAttempt = false
            synchronized(lock) {
                if (action == "use" && attempt.readers > 0) attempt.readers--
                if (active[id] === attempt && attempt.readers <= 0 && !attempt.explicit) { active.remove(id); cancelAttempt = true }
            }
            if (cancelAttempt) { attempt.signal.cancel(); attempt.result.complete(report("cancelled")) }
        }
        var reply = report("offline")
        try {
            reply = try { command(id, operation, attempt.signal) } catch (_: CancellationException) { report("cancelled") }
                catch (_: Exception) { report("offline") }
            if (attempt.signal.isCancelled) reply = report("cancelled")
            trace(operation, reply, attempt.joined)
        } finally {
            callerHook.close()
            synchronized(lock) { if (active[id] === attempt) { active.remove(id); stored[id] = reply; attempt.result.complete(reply) } }
        }
        return Outcome(attempt.generation, attempt.result.getNow(reply))
    }
    private fun trace(operation: String, reply: JSONObject, joined: Boolean) {
        if (operation == "logout") return
        val identity = reply.optString("identity"); val initial = reply.optString("initial").takeIf { it.isNotBlank() }
        if (operation == "login" && initial != null) {
            when (initial) {
                "ready" -> observe("AU01", "Ready")
                "required" -> {
                    observe("AU02", "Needed")
                    if (reply.optBoolean("loginStarted")) {
                        observe("AU04", "Pending"); if (joined) observe("AU06", "Pending")
                        when (identity) { "ready" -> observe("AU07", "Ready"); "required", "cancelled", "changed" -> observe("AU09", "End"); else -> observe("AU08", "Fault") }
                    } else observe("AU05", "End")
                }
                else -> observe("AU03", "Fault")
            }
            return
        }
        when (identity) { "ready" -> observe("AU01", "Ready"); "required" -> { observe("AU02", "Needed"); observe("AU05", "End") }; else -> observe("AU03", "Fault") }
    }
    private fun awaitShared(attempt: Attempt, action: String, signal: CancelSignal): JSONObject {
        val wake = CompletableFuture<JSONObject>()
        attempt.result.whenComplete { value, error -> if (error != null) wake.completeExceptionally(error) else wake.complete(value) }
        val hook = signal.onCancel {
            var cancelAttempt = false
            synchronized(lock) {
                if (action == "use" && attempt.readers > 0) attempt.readers--
                if (active[attempt.id] === attempt && attempt.readers <= 0 && !attempt.explicit) { active.remove(attempt.id); cancelAttempt = true }
            }
            if (cancelAttempt) { attempt.signal.cancel(); attempt.result.complete(report("cancelled")) }
            wake.complete(report("cancelled"))
        }
        val value = try { try { wake.get() } catch (error: Exception) { throw error.cause ?: error } } finally { hook.close() }
        if (value.optString("state") == "cancelled" && signal.isCancelled) signal.ensureActive()
        return value
    }
}

/** A service key is one protected file beside the account credentials, never in the plugin catalogue. */
internal class McpKeyStore(
    private val accounts: File,
    private val beforeSave: () -> Unit = {}
) {
    private fun file(id: String) = File(File(accounts, id), FILE)

    fun configured(id: String): Boolean = runCatching {
        val target = file(id)
        target.isFile && target.readText().trim().isNotEmpty()
    }.getOrDefault(false)

    fun save(id: String, value: String) {
        require(value.isNotBlank() && value.length <= 4096 && '\n' !in value && '\r' !in value) {
            "密钥格式无效"
        }
        beforeSave()
        val target = file(id)
        target.parentFile.mkdirs()
        val temporary = File(target.parentFile, ".key.tmp")
        Files.writeString(temporary.toPath(), value)
        try {
            Files.move(temporary.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun clear(id: String) {
        Files.deleteIfExists(file(id).toPath())
    }

    companion object { const val FILE = "key" }
}
