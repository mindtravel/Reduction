/* Kotlin port of pinned SuperAgent sources/registry.ts; host I/O is supplied by Source kinds. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.sources

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AssessmentThreadContext
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ChannelDelivery
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SendResult
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.ScopeResult
import com.mindtravel.reduction.plugin.harness.superagent.core.SourceScope
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthEntry
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourcePolicy
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SourceInstance as StoredInstance
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean

data class Localized(val zh: String, val en: String)
data class ChannelLink(val url: String, val label: Localized, val triggerId: String? = null)
data class SourceSearch(val threads: List<String> = emptyList(), val terms: List<String> = emptyList())
data class RegisteredInstance(val id: String, val kind: String, val enabled: Boolean, val config: NativeData, val installed: Boolean)
data class VariableSpec(val key: String, val description: Localized)
data class SourceEnvironment(val variables: List<VariableSpec>, val values: (NativeData, Trigger?) -> Map<String,String>)
/** Explicit native Source adapters capture their authenticated Source host. */
data class SourcePolicySync(val ready: (SourcePolicy) -> Boolean,
                           val run: (SourcePolicy, CancelSignal) -> CompletionStage<SourcePolicy>)
data class SourceSetup(val accountFields: List<String>)

interface SourceChannel {
    fun supportsFullReport(channel: ChannelRef): Boolean = false
    fun allowed(address: Map<String,String>, config: NativeData): Boolean = true
    fun send(message: OutboundMessage): CompletionStage<SendResult>
    fun link(address: Map<String,String>, links: Map<String,String>): ChannelLink
}

/** Source callbacks capture their authenticated native services; models never construct a SourceKind. */
data class SourceKind(
    val kind: String,
    val title: Localized,
    val description: Localized,
    val parseConfig: (NativeData) -> NativeData,
    val health: List<String> = emptyList(),
    val fields: List<NativeData> = emptyList(),
    val scope: ((NativeData, NativeData) -> ScopeResult)? = null,
    val channel: SourceChannel? = null,
    val context: ((Trigger, NativeData) -> AssessmentThreadContext)? = null,
    val find: ((String) -> SourceSearch)? = null,
    val repliesTo: ((Trigger) -> String?)? = null,
    /** Admission is validated by the shared Policy schema, independently of this parser. */
    val parsePolicy: ((NativeData) -> NativeData)? = null,
    val environment: SourceEnvironment? = null,
    val policySync: SourcePolicySync? = null,
    /** Read real labels; RuntimeSettings commits the returned map only after a successful read. */
    val refreshLabels: ((CancelSignal) -> CompletionStage<Map<String,String>>)? = null,
    val setup: SourceSetup? = null
)

class SourceRegistry(
    private val settings: () -> SuperAgentSettings,
    private val board: HealthBoard = HealthBoard(),
    private val registered: (SourceKind) -> AutoCloseable = { AutoCloseable {} },
    private val checkOutgoing: (OutboundMessage) -> Unit = {}
) : SourceScope, ChannelDelivery {
    private val monitor = Any()
    private val kinds = linkedMapOf<String,SourceKind>()
    private val health = linkedMapOf<String,HealthEntry>()
    fun register(kind: SourceKind): AutoCloseable = synchronized(monitor) {
        check(kind.kind !in kinds) { "Source kind already registered: " + kind.kind }
        fun refused(name: String) = IllegalStateException("Source kind "+kind.kind+" declares the health entry $name, which another part reports")
        kind.health.firstOrNull { it.startsWith("sync:") }?.let { throw refused(it) }
        val entries = linkedMapOf<String,HealthEntry>()
        fun release() { for ((name,entry) in entries) { entry.release(); health.remove(name) } }
        for (name in kind.health) {
            try { entries[name] = board.claim(name,Health("starting","")) }
            catch (failure: Throwable) { release(); throw refused(name) }
        }
        health.putAll(entries)
        kinds[kind.kind] = kind
        val unregister = try { registered(kind) } catch (failure: Throwable) {
            kinds.remove(kind.kind);release();throw failure
        }
        val held = AtomicBoolean(true)
        AutoCloseable {
            synchronized(monitor) {
                if (held.compareAndSet(true,false)) { kinds.remove(kind.kind);release();unregister.close() }
            }
        }
    }
    fun healthEntries(names: List<String>): Map<String,HealthEntry> = synchronized(monitor) {
        names.mapNotNull { name -> health[name]?.let { name to it } }.toMap()
    }
    fun kind(id: String): SourceKind? = synchronized(monitor) { kinds[id] }
    private fun installed(): List<SourceKind> = synchronized(monitor) { kinds.values.toList() }
    fun instances(value: SuperAgentSettings = settings()): List<RegisteredInstance> {
        val kinds = installed().sortedBy { it.kind }
        val ids = kinds.map { it.kind }.toSet()
        return kinds.map { resolve(it,value.sources[it.kind]) } +
            value.sources.filterKeys { it !in ids }.map { (id,stored) -> RegisteredInstance(id,id,stored.enabled,stored.config,false) }
    }
    fun instance(id: String, value: SuperAgentSettings = settings()): RegisteredInstance? =
        kind(id)?.let { resolve(it,value.sources[id]) }
    fun validate(id: String, value: StoredInstance): StoredInstance {
        val kind = kind(id) ?: error("Source kind not installed: $id")
        return StoredInstance(value.enabled,kind.parseConfig(value.config))
    }
    /** The upstream registry appends admission after the kind's fields; keep this intermediate order for settings receipts. */
    fun validatePolicyValues(parts: Map<String,SourcePolicy>): Map<String,NativeData> = parts.mapValues { (id,part) ->
        val parse = kind(id)?.parsePolicy
        if (parse == null) part.toValue() else LinkedHashMap(parse(part.toValue().filterKeys { it != "admission" })).apply {
            put("admission", part.admission.mapValues { it.value.toValue() })
        }
    }
    fun validatePolicy(parts: Map<String,SourcePolicy>): Map<String,SourcePolicy> = parts.mapValues { (id,part) ->
        val parse = kind(id)?.parsePolicy
        if (parse == null) part else SourcePolicy.parse(parse(part.toValue().filterKeys { it != "admission" })).copy(admission=part.admission)
    }
    fun policyPart(id: String, value: SuperAgentSettings = settings()): SourcePolicy? {
        val parse = kind(id)?.parsePolicy ?: return null
        val part = value.policy.sources[id]
        val parsed = try { parse(part?.toValue()?.filterKeys { it != "admission" } ?: emptyMap()) }
            catch (_: IllegalArgumentException) { parse(emptyMap()) }
        return SourcePolicy.parse(parsed).copy(admission=part?.admission ?: emptyMap())
    }
    override fun enabled(source: String): Boolean = instance(source)?.enabled == true
    override fun channelAllowed(channel: ChannelRef): Boolean = channelAllowed(channel,settings())
    fun channelAllowed(channel: ChannelRef, value: SuperAgentSettings): Boolean {
        val kind = kind(channel.source) ?: return false
        val instance = resolve(kind,value.sources[channel.source])
        return instance.enabled && (kind.channel?.allowed(channel.address,instance.config) ?: true)
    }
    override fun send(message: OutboundMessage): CompletionStage<SendResult> {
        val kind = kind(message.channel.source) ?: return CompletableFuture.completedFuture(SendResult.waiting)
        return kind.channel?.send(message) ?: CompletableFuture.completedFuture(SendResult.gone)
    }
    override fun validateOutgoing(message: OutboundMessage) = checkOutgoing(message)
    fun link(channel: ChannelRef, links: Map<String,String>): ChannelLink =
        kind(channel.source)?.channel?.link(channel.address,links) ?: ChannelLink("",Localized(channel.source,channel.source))
    fun find(query: String): SourceSearch {
        val found = installed().mapNotNull { it.find?.invoke(query) }
        return SourceSearch(found.flatMap { it.threads }.distinct(),found.flatMap { it.terms }.distinct())
    }
    fun repliesTo(trigger: Trigger): String? = kind(trigger.source)?.repliesTo?.invoke(trigger)
    fun threadContext(trigger: Trigger, value: SuperAgentSettings = settings()): AssessmentThreadContext? {
        val kind = kind(trigger.source) ?: return null
        return kind.context?.invoke(trigger,resolve(kind,value.sources[kind.kind]).config)
    }
    fun declarations(): List<Pair<String,List<VariableSpec>>> = installed().sortedBy { it.kind }
        .mapNotNull { kind -> kind.environment?.let { kind.kind to it.variables } }
    fun environments(value: SuperAgentSettings = settings()): List<Pair<SourceKind,RegisteredInstance>> =
        installed().sortedBy { it.kind }.mapNotNull { kind ->
            val instance = resolve(kind,value.sources[kind.kind])
            if (kind.environment != null && instance.enabled) kind to instance else null
        }
    override fun scope(source: String, meta: NativeData): ScopeResult = scope(source,meta,settings())
    fun scope(source: String, meta: NativeData, value: SuperAgentSettings): ScopeResult {
        val kind = kind(source)
        val stored = value.sources[source]
        if (kind == null) return if (stored == null) ScopeResult(true,false) else ScopeResult(false,reason="source_not_installed")
        val instance = resolve(kind,stored)
        if (!instance.enabled) return ScopeResult(false,reason="source_disabled")
        return kind.scope?.invoke(meta,instance.config) ?: ScopeResult(true,false)
    }
    private fun resolve(kind: SourceKind, stored: StoredInstance?): RegisteredInstance {
        val config = try { kind.parseConfig(stored?.config ?: emptyMap()) } catch (_: IllegalArgumentException) { null }
        return RegisteredInstance(kind.kind,kind.kind,config != null && (stored?.enabled ?: true),config ?: kind.parseConfig(emptyMap()),true)
    }
}
