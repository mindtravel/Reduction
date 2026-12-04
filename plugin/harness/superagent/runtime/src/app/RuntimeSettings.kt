/* Port of pinned SuperAgent app/settings.ts. MIT; see bundled upstream LICENSE. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthEntry
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.EvalConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.ExecutorConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.POLICY_REVISION
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyEffects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyVersion
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourcePolicySync
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

class SettingsConflict(message: String) : IllegalStateException(message)
/** A trusted caller supplies both cancellation and a current authorization check; origin grants no authority. */
interface SettingsAuthority {
    /** Serialize one synchronous read or commit with authorization changes; never wait on asynchronous work here. */
    fun <T> withCurrent(action: () -> T): T
}
data class SettingsInvocation(val signal: CancelSignal, val authority: SettingsAuthority? = null, val authorize: () -> Unit) {
    constructor(signal: CancelSignal, authorize: () -> Unit) : this(signal, null, authorize)
    fun <T> withCurrent(action: () -> T): T {
        val gate = authority
        return if (gate == null) action() else gate.withCurrent(action)
    }
}
data class SettingsRetryTiming(val initialMs: Long = 60_000, val maximumMs: Long = 3_600_000) {
    init { require(initialMs > 0 && maximumMs >= initialMs) }
}
/** Required native checks and effects. None may return fake success or silently skip an unavailable capability. */
interface RuntimeSettingsHost {
    fun configured(): Boolean
    fun validateRoleModel(role: SessionRole, candidate: RoleModel, signal: CancelSignal): CompletionStage<Unit>
    fun checkAccounts(block: String, candidate: SuperAgentSettings, signal: CancelSignal): CompletionStage<Unit>
    fun blockCommands(blocked: List<String>, signal: CancelSignal): CompletionStage<Unit>
    /** Request the actual restart after the current caller receives its response, as upstream Setup.restart does. */
    fun restart()
    /** The installation's localeCompare-equivalent ordering of display names. */
    fun compareLabels(first: String, second: String): Int
}

class RuntimeSettings(private val runtime: WorkspaceRuntime, private val host: RuntimeSettingsHost,
                      private val retryTiming: SettingsRetryTiming = SettingsRetryTiming()) : AutoCloseable {
    private val store get() = runtime.store
    private val sources get() = runtime.sources
    private val closed = AtomicBoolean()
    private val retryLock = Any()
    private data class Retry(val timer: ScheduledFuture<*>, val wait: Long)
    private val retries = linkedMapOf<String, Retry>()
    private val syncs = linkedMapOf<String, HealthEntry>()
    private var lifetimeRegistration: AutoCloseable? = null
    init { lifetimeRegistration = runtime.lifetime.onCancel(::close) }

    fun current(): SuperAgentSettings = store.settings()
    fun view(): JSONObject {
        val value = current()
        fun blockValue(name: String, data: Any?) = JSONObject().put("revision", store.blockRevision(name)).put("value", wrap(data))
        return JSONObject().put("revision", store.get("settings-revision") ?: 0)
            .put("pause", blockValue("pause", mapOf("paused" to value.paused)))
            .put("eval", blockValue("eval", value.eval.toValue())).put("executor", blockValue("executor", value.executor.toValue()))
            .put("policy", JSONObject().put("revision", store.blockRevision("policy")).put("rules", JSONArray(value.policy.rules.map {
                JSONObject().put("id", it.id).put("name", it.name).put("enabled", it.enabled) }))
                .put("allowed", JSONObject(value.policy.sources.mapValues { it.value.allowed.size })).put("read", "settings/policy"))
            .put("sources", JSONArray(sources.instances(value).map { instance -> JSONObject().put("id", instance.id).put("kind", instance.kind)
                .put("enabled", instance.enabled).put("installed", instance.installed).put("revision", store.blockRevision("source:" + instance.id))
                .put("read", "settings/source:" + instance.id) }))
    }
    fun block(name: String): JSONObject {
        val settings = current()
        val value: Any? = when (name) {
            "pause" -> mapOf("paused" to settings.paused); "policy" -> settings.policy.toValue()
            "eval" -> settings.eval.toValue(); "executor" -> settings.executor.toValue()
            else -> if (name.startsWith("source:")) sources.instances(settings).find { it.id == name.substring(7) }
                ?.let { mapOf("enabled" to it.enabled, "config" to it.config) } else null
        }
        if (value == null) throw UserError("unknownBlock", mapOf("block" to name))
        return JSONObject().put("block", name).put("revision", store.blockRevision(name)).put("value", wrap(value))
    }

    private data class Plan(val block: String, val kind: String, val id: String, val parsed: Any,
                            val current: SuperAgentSettings, val candidate: SuperAgentSettings, val model: RoleModel?)
    private data class ParsedPolicy(val value: PolicyConfig, val wire: NativeData)
    private data class Saved(val block: String, val changed: Boolean, val policyChanged: Boolean, val restarting: Boolean,
                             val blocked: List<String>?, val revision: Long)
    fun save(block: String, value: Any?, revision: Long, origin: String, invocation: SettingsInvocation): CompletableFuture<JSONObject> = operation(invocation) { op ->
        control(op) {
            requireOrigin(origin)
            if (revision != store.blockRevision(block)) throw SettingsConflict("Settings changed. Reload before saving.")
            val kind = if (block.startsWith("source:")) "source" else block
            val id = if (kind == "source") block.substring(7) else block
            if (kind !in setOf("policy", "eval", "executor", "source")) throw UserError("unknownBlock", mapOf("block" to block))
            if (kind == "source" && sources.kind(id) == null) throw UserError("sourceNotInstalled", mapOf("source" to id))
            val parsed = parse(kind, id, value)
            val current = store.settings()
            val candidate = SuperAgentSettings.parse(merge(current, kind, id, parsed).encode())
            val model = when (kind) { "eval" -> candidate.eval.model; "executor" -> candidate.executor.model; else -> null }
            val previous = when (kind) { "eval" -> current.eval.model; "executor" -> current.executor.model; else -> null }
            Plan(block, kind, id, if (parsed is ParsedPolicy) parsed else extract(candidate, kind, id), current, candidate,
                model.takeIf { it != null && PolicyJson.stringify(it.toValue()) != PolicyJson.stringify(previous?.toValue()) })
        }.thenCompose { plan ->
            val checked = if (plan.model == null) done(Unit) else control(op) {
                try { host.validateRoleModel(if (plan.kind == "eval") SessionRole.orchestrator else SessionRole.worker, plan.model, op.signal) }
                catch (error: Throwable) { failed<Unit>(error) }
            }.thenCompose { it }.handle { _, failure ->
                if (failure != null) throw UserError("modelUnavailable", mapOf("block" to block, "error" to errorText(unwrap(failure))))
                Unit
            }
            checked.thenCompose { control(op) {
                guard(plan.current, plan.candidate, plan.kind, origin)
                if (setupChanged(plan.current, plan.candidate)) host.checkAccounts(block, plan.candidate, op.signal) else done(Unit)
            }.thenCompose { it } }.thenCompose {
                control(op) { store.atomic {
                    op.check()
                    if (revision != store.blockRevision(block)) throw SettingsConflict("Settings changed during the checks. Reload before saving.")
                    // Unrelated blocks may have changed during model/account I/O.
                    val old = store.settings(); val settings = SuperAgentSettings.parse(merge(old, plan.kind, plan.id, plan.parsed).encode())
                    guard(old, settings, plan.kind, origin)
                    if (settings.encode() == old.encode()) return@atomic Saved(block, false, false, false, null, store.blockRevision(block))
                    val restarting = setupChanged(old, settings) || !host.configured()
                    val before = policyVersion(old)
                    // settings.ts computes this before SettingsSchema normalizes the Source
                    // fields for storage. The historical receipt must retain that exact hash.
                    val after = (plan.parsed as? ParsedPolicy)?.wire?.let { wire -> key(POLICY_REVISION, PolicyJson.stringify(linkedMapOf(
                        "rules" to wire["rules"], "mode" to settings.eval.mode, "sources" to wire["sources"]))) } ?: policyVersion(settings)
                    val changes = if (before == after) emptyMap() else policyEffects(store.tickets.open(), old, settings) { version ->
                        SourceScope { source, meta -> sources.scope(source, meta, version) }
                    }
                    op.check()
                    store.saveSettings(settings, SettingsSaveRecord(origin, after, before != after, changes.keys.toList(), block))
                    if (origin != "tool") notify(block, runtimeSettingsChangedPaths(old.toValue(), settings.toValue()))
                    if (before != after) runtime.engine.policyChanged(before, after, changes)
                    Saved(block, true, before != after, restarting,
                        settings.executor.blockedCommands.takeIf { it.joinToString(" ") != old.executor.blockedCommands.joinToString(" ") }, store.blockRevision(block))
                } }
            }.thenCompose { saved ->
                val applied = if (saved.blocked == null) done(Unit) else control(op) { host.blockCommands(saved.blocked, op.signal) }.thenCompose { it }
                applied.thenCompose {
                    val delivered = if (saved.restarting) done("pending") else delivery(op, "settings:" + saved.block)
                    delivered.thenCompose { status -> control(op) {
                        if (saved.changed) { if (saved.restarting) host.restart() else runtime.passes.request() }
                        JSONObject().put("saved", true).put("revision", store.blockRevision(saved.block)).put("policy_changed", saved.policyChanged)
                            .put("restarting", saved.restarting).put("context_delivery", status)
                    } }
                }
            }
        }
    }
    fun pause(paused: Boolean, origin: String, invocation: SettingsInvocation): CompletableFuture<JSONObject> = operation(invocation) { op ->
        control(op) {
            requireOrigin(origin)
            store.atomic {
                val old = current()
                if (old.paused == paused) false else {
                    op.check()
                    store.saveSettings(old.copy(paused = paused), SettingsSaveRecord(origin, policyVersion(old), false, emptyList(), "pause"))
                    if (origin != "tool") notify("pause", listOf("paused"))
                    true
                }
            }
        }.thenCompose { changed ->
            if (!changed) done(JSONObject().put("paused", paused)) else delivery(op, "settings:pause").thenCompose {
                control(op) { runtime.passes.request(); JSONObject().put("paused", paused) }
            }
        }
    }
    fun syncable(): List<String> = if (!host.configured()) emptyList() else sources.instances().filter { it.installed && it.enabled }.mapNotNull { instance ->
        val sync = sources.kind(instance.id)?.policySync; val part = sources.policyPart(instance.id)
        instance.id.takeIf { sync != null && part != null && sync.ready(part) }
    }
    private data class SyncRead(val revision: Long, val part: SourcePolicy, val adapter: SourcePolicySync, val health: HealthEntry)
    fun sync(id: String, invocation: SettingsInvocation): CompletableFuture<SourcePolicy> = operation(invocation) { op ->
        control(op) {
            if (id !in syncable()) throw UserError("nothingToSync", mapOf("source" to id))
            SyncRead(store.blockRevision("policy"), requireNotNull(sources.policyPart(id)), requireNotNull(sources.kind(id)?.policySync), syncHealth(id))
        }.thenCompose { read ->
            val result = CompletableFuture<SourcePolicy>()
            val work = control(op) { read.adapter.run(read.part, op.signal) }.thenCompose { it }.thenCompose { returned ->
                control(op) {
                    if (read.revision != store.blockRevision("policy")) throw SettingsConflict("Policy changed during synchronization. Retry with the current settings.")
                    val part = SourcePolicy.parse(PolicyJson.parse(PolicyJson.stringify(returned.toValue())))
                    val policy = current().policy
                    val changed = PolicyJson.stringify(part.toValue()) != PolicyJson.stringify(policy.sources[id]?.toValue())
                    Triple(part, policy.copy(sources = LinkedHashMap(policy.sources).apply { put(id, part) }), changed)
                }.thenCompose { (part, policy, changed) ->
                    val saved = if (changed) save("policy", policy.toValue(), read.revision, "sync", op.invocation.copy(signal = op.signal)) else done(JSONObject())
                    saved.thenCompose { control(op) {
                        read.health.set(Health("ready", part.allowed.size.toString() + " allowed", timestamp()))
                        retrySync(id, false); part
                    } }
                }
            }
            work.whenComplete { value, failure ->
                if (failure == null) result.complete(value) else {
                    val error = unwrap(failure)
                    runtime.command {
                        if (!closed.get()) { read.health.set(Health("error", "Error: " + errorText(error), timestamp())); retrySync(id, true) }
                    }.whenComplete { _, _ -> result.completeExceptionally(error) }
                }
            }
            result
        }
    }
    fun refreshLabels(id: String, invocation: SettingsInvocation): CompletableFuture<JSONObject> = operation(invocation) { op ->
        control(op) {
            val instance = sources.instance(id); val read = instance?.let { sources.kind(it.kind)?.refreshLabels } ?: throw UserError("noLabels")
            Pair((store.get("source-labels:" + id) as? JSONObject)?.keys()?.asSequence()?.toSet().orEmpty(), read)
        }.thenCompose { (before, read) -> control(op) { read(op.signal) }.thenCompose { it }.thenCompose { returned -> control(op) {
            val after = LinkedHashMap(returned)
            store.atomic { op.check(); store.sql { sql -> sql.execute("INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                "source-labels:" + id, PolicyJson.stringify(after)) } }
            val added = after.filterKeys { it !in before }.values.sortedWith(Comparator(host::compareLabels))
            JSONObject().put("added", JSONArray(added))
        } } }
    }

    private fun parse(kind: String, id: String, value: Any?): Any {
        val input = PolicyJson.fromJson(value)
        return when (kind) {
            "policy" -> {
                val policy = PolicyConfig.parse(input)
                @Suppress("UNCHECKED_CAST")
                val records = PolicyJson.parse(PolicyJson.stringify(sources.validatePolicyValues(policy.sources))) as Map<String, NativeData>
                ParsedPolicy(policy.copy(sources = records.mapValues { SourcePolicy.parse(it.value) }),
                    linkedMapOf("rules" to policy.rules.map { it.toValue() }, "sources" to records))
            }
            "eval" -> EvalConfig.parse(input)
            "executor" -> ExecutorConfig.parse(input)
            else -> {
                require(input is Map<*, *> && input["enabled"] is Boolean && input.containsKey("config")) { "Source block requires enabled and config" }
                val config = input["config"]; require(config is Map<*, *> && config.keys.all { it is String }) { "Source config must be an object" }
                @Suppress("UNCHECKED_CAST") sources.validate(id, SourceInstance(input["enabled"] as Boolean, config as NativeData))
            }
        }
    }
    private fun extract(settings: SuperAgentSettings, kind: String, id: String): Any = when (kind) {
        "policy" -> settings.policy; "eval" -> settings.eval; "executor" -> settings.executor; else -> settings.sources.getValue(id)
    }
    private fun merge(settings: SuperAgentSettings, kind: String, id: String, value: Any) = when (kind) {
        "policy" -> settings.copy(policy = if (value is ParsedPolicy) value.value else value as PolicyConfig); "eval" -> settings.copy(eval = value as EvalConfig)
        "executor" -> settings.copy(executor = value as ExecutorConfig)
        else -> settings.copy(sources = LinkedHashMap(settings.sources).apply { put(id, value as SourceInstance) })
    }
    private fun guard(before: SuperAgentSettings, after: SuperAgentSettings, kind: String, origin: String) {
        if (origin == "panel") return
        fun environment(value: SuperAgentSettings) = PolicyJson.stringify(listOf(value.executor.directory, value.executor.prepare, value.executor.blockedCommands))
        if (kind == "executor" && environment(before) != environment(after)) throw UserError("panelOnlyEnvironment")
        if (kind == "source" && setupChanged(before, after)) throw UserError("panelOnlyAccounts")
    }
    private fun setupChanged(before: SuperAgentSettings, after: SuperAgentSettings): Boolean {
        val fields = linkedMapOf("github" to listOf("repository", "cli"), "feishu" to listOf("cli"))
        for (instance in sources.instances()) sources.kind(instance.kind)?.setup?.let { setup ->
            fields[instance.id] = (fields[instance.id].orEmpty() + setup.accountFields).distinct()
        }
        fun values(settings: SuperAgentSettings) = fields.map { (id, keys) -> keys.map { settings.sources[id]?.config?.get(it) ?: "" } }
        return PolicyJson.stringify(values(before)) != PolicyJson.stringify(values(after))
    }
    private fun notify(block: String, changed: List<String>) = runtime.notify(RuntimeNotice("settings:" + block,
        JSONObject().put("settings_saved", block).put("changed", JSONArray(changed)).put("read", "settings/" + block), "Settings saved: " + block))
    private fun delivery(op: Operation, name: String): CompletionStage<String> = runtime.effects.idle(EffectKind.notice).thenCompose {
        control(op) { if (runtime.effects.pending(EffectKind.notice, name)) "pending" else "injected" }
    }
    private fun syncHealth(id: String): HealthEntry = synchronized(retryLock) { syncs.getOrPut(id) { runtime.board.claim("sync:" + id) } }
    private fun retrySync(id: String, failed: Boolean) = synchronized(retryLock) {
        val previous = retries.remove(id); previous?.timer?.cancel(false)
        if (!failed || closed.get() || runtime.lifetime.isCancelled) return@synchronized
        val wait = if (previous == null) retryTiming.initialMs else minOf(previous.wait * 2, retryTiming.maximumMs)
        val timer = runtime.control.schedule({
            sync(id, SettingsInvocation(runtime.lifetime) { runtime.lifetime.ensureActive() }).whenComplete { _, _ -> }
        }, wait, TimeUnit.MILLISECONDS)
        retries[id] = Retry(timer, wait)
    }
    internal fun retryWaitMillis(id: String): Long? = synchronized(retryLock) { retries[id]?.wait }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(retryLock) { retries.values.forEach { it.timer.cancel(false) }; retries.clear(); syncs.values.forEach { it.release() }; syncs.clear() }
        lifetimeRegistration?.close()
    }
    private inner class Operation(val invocation: SettingsInvocation) : AutoCloseable {
        val signal = CancelSignal()
        private val links = listOf(runtime.lifetime.onCancel(signal::cancel), invocation.signal.onCancel(signal::cancel))
        fun check() { check(!closed.get()) { "Settings service is closed" }; signal.ensureActive(); invocation.authorize() }
        override fun close() { links.forEach { it.close() } }
    }
    private fun <T> operation(invocation: SettingsInvocation, action: (Operation) -> CompletionStage<T>): CompletableFuture<T> {
        val op = Operation(invocation)
        val result = try { action(op).toCompletableFuture() } catch (failure: Throwable) { failed<T>(failure) }
        result.whenComplete { _, _ -> op.close() }; return result
    }
    private fun <T> control(op: Operation, action: () -> T) = runtime.command { op.invocation.withCurrent { op.check(); action() } }
    private fun requireOrigin(origin: String) { require(origin in setOf("panel", "tool", "sync")) { "Unknown settings origin" } }
    private fun timestamp() = instantTime(Instant.now())
    private fun errorText(error: Throwable) = error.message ?: error.toString()
    private fun unwrap(error: Throwable): Throwable = if ((error is CompletionException || error is ExecutionException) && error.cause != null) unwrap(error.cause!!) else error
    private fun <T> done(value: T): CompletableFuture<T> = CompletableFuture.completedFuture(value)
    private fun <T> failed(error: Throwable): CompletableFuture<T> = CompletableFuture<T>().also { it.completeExceptionally(error) }
    private fun wrap(value: Any?): Any = value?.let { org.json.JSONTokener(PolicyJson.stringify(it)).nextValue() } ?: JSONObject.NULL
}

/** Pinned notices.changedPaths: bounded leaf paths, preserving missing-vs-null and JSON object order. */
fun runtimeSettingsChangedPaths(before: Any?, after: Any?, path: String = ""): List<String> {
    val missing = Any()
    fun objectLike(value: Any?) = value is Map<*, *> || value is List<*>
    fun keys(value: Any?): List<String> = when (value) {
        is Map<*, *> -> value.keys.map { it as String }.sortedWith { first, second ->
            fun index(name: String) = name.takeIf { Regex("0|[1-9][0-9]*").matches(it) }?.toLongOrNull()?.takeIf { it in 0..4_294_967_294L }
            val a = index(first); val b = index(second)
            when { a != null && b != null -> a.compareTo(b); a != null -> -1; b != null -> 1; else -> 0 }
        }
        is List<*> -> value.indices.map(Int::toString)
        else -> emptyList()
    }
    fun at(value: Any?, key: String): Any? = when (value) {
        is Map<*, *> -> if (value.containsKey(key)) value[key] else missing
        is List<*> -> { val index = key.toIntOrNull(); if (index != null && index in value.indices) value[index] else missing }
        else -> missing
    }
    fun walk(left: Any?, right: Any?, name: String): List<String> {
        if (left === missing && right === missing || left !== missing && right !== missing && PolicyJson.stringify(left) == PolicyJson.stringify(right)) return emptyList()
        if (!objectLike(left) || !objectLike(right)) return listOf(name)
        return (keys(left) + keys(right)).distinct().flatMap { key -> walk(at(left, key), at(right, key), if (name.isEmpty()) key else name + "." + key) }.take(20)
    }
    return walk(PolicyJson.fromJson(before), PolicyJson.fromJson(after), path)
}
