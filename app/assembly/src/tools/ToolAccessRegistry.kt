package com.mindtravel.reduction.app.assembly.tools

import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessAuthority
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessBatchOutcome
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessCall
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessContext
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessDeclaration
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessHost
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessLifecycle
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessOutcome
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessReason
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessSession
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAccessStatus
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAttemptRecord
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAuditRecord
import com.mindtravel.reduction.runtime.api.toolaccess.ToolAuditSnapshot
import com.mindtravel.reduction.runtime.api.toolaccess.ToolBinding
import com.mindtravel.reduction.runtime.api.toolaccess.ToolCatalog
import com.mindtravel.reduction.runtime.api.toolaccess.ToolClock
import com.mindtravel.reduction.runtime.api.toolaccess.ToolComposition
import com.mindtravel.reduction.runtime.api.toolaccess.ToolCredentialResolver
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffectInvocation
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffectState
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEffects
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEntryEvidence
import com.mindtravel.reduction.runtime.api.toolaccess.ToolEntryPoint
import com.mindtravel.reduction.runtime.api.toolaccess.ToolManifest
import com.mindtravel.reduction.runtime.api.toolaccess.ToolResourceFactory
import com.mindtravel.reduction.runtime.api.toolaccess.ToolSessionState

import com.mindtravel.reduction.runtime.api.model.ToolArguments
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Canonical catalog plus the one context-bound authorization/execution registry. */
class ToolAccessRegistry(
    private val authority: ToolAccessAuthority,
    private val effects: ToolEffects,
    private val credentials: ToolCredentialResolver,
    private val resources: ToolResourceFactory,
    private val clock: ToolClock
) {
    private val lock = Any()
    private val auditRows = CopyOnWriteArrayList<ToolAuditRecord>()
    private val evidence = CopyOnWriteArrayList<ToolEntryEvidence>()
    private val activeSessions = mutableSetOf<String>()
    private var catalogRevision = 0L
    private var catalog = mapOf<String, ToolManifest>()

    fun compose(definitions: List<ToolManifest>): ToolComposition = synchronized(lock) {
        val frozen = definitions.map { it.freeze() }
        val ids = frozen.map { it.id }
        if (ids.distinct().size != ids.size) {
            return ToolComposition(false, catalog(), ToolAccessReason.DUPLICATE_TOOL)
        }
        if (frozen.any { !validSchema(it.spec) }) {
            return ToolComposition(false, catalog(), ToolAccessReason.INVALID_ARGUMENTS)
        }
        val nextRevision = "catalog-${++catalogRevision}"
        catalog = frozen.associateBy { it.id }
        ToolComposition(true, ToolCatalog(nextRevision, catalog.keys.toSet()))
    }

    fun catalog(): ToolCatalog = ToolCatalog("catalog-$catalogRevision", synchronized(lock) { catalog.keys.toSet() })

    fun bind(context: ToolAccessContext): ToolBinding = open(context, null)

    fun enter(entryPoint: ToolEntryPoint, context: ToolAccessContext): ToolBinding {
        val binding = open(context, entryPoint)
        val session = binding.session ?: return binding
        val record = authority.attempt(context.host.attemptId) ?: return binding
        evidence += ToolEntryEvidence(
            entryPoint = entryPoint,
            hostRequestId = UUID.randomUUID().toString(),
            attemptRecordId = record.recordId,
            actualHost = authority.host().freeze(),
            modelRequestTools = session.declarations().map { it.id }.toSet()
        )
        return binding
    }

    fun entryEvidence(): List<ToolEntryEvidence> = evidence.toList()

    fun audit(): ToolAuditSnapshot {
        val rows = auditRows.toList()
        val json = JSONArray(rows.map { row ->
            JSONObject().put("callId", row.callId).put("toolId", row.toolId).put("actor", row.actor.name)
                .put("attemptId", row.attemptId).put("generation", row.generation)
                .put("grantRevision", row.grantRevision).put("configurationRevision", row.configurationRevision)
                .put("status", row.status.name).put("reason", row.reason?.name ?: JSONObject.NULL)
                .put("effect", row.effect.name).put("effectReceipt", row.effectReceipt ?: JSONObject.NULL)
        }).toString()
        return ToolAuditSnapshot(rows, json)
    }

    private fun open(context: ToolAccessContext, entryPoint: ToolEntryPoint?): ToolBinding = synchronized(lock) {
        if (activeSessions.isNotEmpty()) return ToolBinding(null, ToolAccessReason.RESOURCE_NOT_RELEASED)
        val frozen = context.freeze()
        val currentHost = authority.host().freeze()
        val currentConfig = authority.configuration().freeze()
        if (frozen.host != currentHost || frozen.configuration != currentConfig)
            return ToolBinding(null, ToolAccessReason.INVALID_CONTEXT)
        val record = authority.attempt(frozen.host.attemptId)
            ?: return ToolBinding(null, ToolAccessReason.INVALID_CONTEXT)
        if (record.host != frozen.host || (entryPoint != null && record.entryPoint != entryPoint))
            return ToolBinding(null, ToolAccessReason.INVALID_CONTEXT)
        if (frozen.host.catalogRevision != catalog().revision)
            return ToolBinding(null, ToolAccessReason.INVALID_CONTEXT)
        val session = Session(frozen, entryPoint, record, authority.grantedTools().toSet())
        activeSessions += session.sessionId()
        ToolBinding(session)
    }

    private inner class Session(
        private val bound: ToolAccessContext,
        private val entryPoint: ToolEntryPoint?,
        private val record: ToolAttemptRecord,
        private val granted: Set<String>
    ) : ToolAccessSession {
        private val snapshot = synchronized(lock) { catalog.values.toList() }
        private val declarations = snapshot.filter { allows(bound.host, it, granted) }
            .map { ToolAccessDeclaration(it.id, ToolSpec.fromDeclaration(it.spec.toJson())) }
        private val byId = snapshot.associateBy { it.id }
        private val allowed = declarations.map { it.id }.toSet()
        private val resource = resources.acquire(bound.host.attemptId)
        private val sessionId = UUID.randomUUID().toString()
        @Volatile private var state = ToolSessionState.BOUND
        @Volatile private var cancelled = false
        @Volatile private var released = false
        @Volatile private var closing = false
        private val callIds = mutableSetOf<String>()
        private val callOutcomes = mutableMapOf<String, ToolAccessOutcome>()
        private val callReceipts = mutableMapOf<String, String?>()

        fun sessionId(): String = sessionId

        override fun declarations(): List<ToolAccessDeclaration> = declarations.map {
            ToolAccessDeclaration(it.id, ToolSpec.fromDeclaration(it.spec.toJson()))
        }

        override fun invoke(call: ToolAccessCall): ToolAccessOutcome {
            val prepared = when (val prepared = prepare(call)) {
                is PrepareResult.Ready -> prepared
                is PrepareResult.Rejected -> return prepared.outcome
            }
            val rejection = synchronized(this) { claim(prepared) }
            if (rejection != null) return rejection
            return executeClaimed(prepared)
        }

        override fun invokeBatch(calls: List<ToolAccessCall>): ToolAccessBatchOutcome {
            val ids = calls.map { it.id }
            if (ids.distinct().size != ids.size) {
                val outcome = rejected(calls.last(), ToolAccessReason.INVALID_ARGUMENTS, removeClaim = false)
                return ToolAccessBatchOutcome(false, listOf(outcome), ToolAccessReason.INVALID_ARGUMENTS)
            }
            val prepared = mutableListOf<PrepareResult.Ready>()
            for (call in calls) {
                when (val plan = prepare(call)) {
                    is PrepareResult.Ready -> prepared += plan
                    is PrepareResult.Rejected -> return ToolAccessBatchOutcome(false, listOf(plan.outcome), plan.outcome.reason)
                }
            }
            synchronized(this) {
                if (state == ToolSessionState.CLOSED || cancelled || closing) {
                    val outcome = rejected(calls.last(), ToolAccessReason.CANCELLED, removeClaim = false)
                    return ToolAccessBatchOutcome(false, listOf(outcome), ToolAccessReason.CANCELLED)
                }
                val collision = prepared.firstOrNull { it.call.id in callIds }
                if (collision != null) {
                    val outcome = duplicateOutcome(collision.call)
                    return ToolAccessBatchOutcome(false, listOf(outcome), outcome.reason)
                }
                val host = authority.host()
                val config = authority.configuration()
                val currentRecord = authority.attempt(bound.host.attemptId)
                if (currentRecord == null || currentRecord.host != bound.host || host != bound.host) {
                    val outcome = rejected(calls.last(), ToolAccessReason.CONTEXT_INVALIDATED, removeClaim = false)
                    return ToolAccessBatchOutcome(false, listOf(outcome), ToolAccessReason.CONTEXT_INVALIDATED)
                }
                if (config != bound.configuration) {
                    val outcome = rejected(calls.last(), ToolAccessReason.CONFIGURATION_CHANGED, removeClaim = false)
                    return ToolAccessBatchOutcome(false, listOf(outcome), ToolAccessReason.CONFIGURATION_CHANGED)
                }
                val currentGranted = authority.grantedTools()
                if (prepared.any { it.call.toolId !in currentGranted }) {
                    val outcome = rejected(calls.last(), ToolAccessReason.PERMISSION, removeClaim = false)
                    return ToolAccessBatchOutcome(false, listOf(outcome), ToolAccessReason.PERMISSION)
                }
                prepared.forEach { callIds += it.call.id }
                state = ToolSessionState.ACTIVE
            }
            val outcomes = prepared.map { executeClaimed(it) }
            return ToolAccessBatchOutcome(outcomes.all { it.status == ToolAccessStatus.SUCCEEDED }, outcomes)
        }

        override fun cachedHandle(toolId: String): (ToolAccessCall) -> ToolAccessOutcome =
            { call -> invoke(call) }

        override fun cancel() {
            synchronized(this) {
                if (state == ToolSessionState.CLOSED) return
                cancelled = true
                closing = true
                state = ToolSessionState.CLOSING
            }
            resource.requestStop()
        }

        override fun lifecycle(): ToolAccessLifecycle = ToolAccessLifecycle(state, released)

        override fun close() {
            synchronized(this) {
                if (state == ToolSessionState.CLOSED) return
                cancelled = true
                closing = true
                state = ToolSessionState.CLOSING
            }
            resource.requestStop()
            val exited = try {
                resource.awaitExit(1000)
            } catch (_: Throwable) {
                false
            }
            synchronized(this) {
                if (released) return
                if (exited) {
                    released = true
                    state = ToolSessionState.CLOSED
                    synchronized(lock) { activeSessions.remove(sessionId) }
                } else {
                    state = ToolSessionState.UNRELEASED
                }
            }
        }

        private fun prepare(call: ToolAccessCall): PrepareResult = synchronized(this) {
            if (state == ToolSessionState.CLOSED || cancelled || closing)
                return PrepareResult.Rejected(rejected(call, ToolAccessReason.CANCELLED, removeClaim = false))
            if (call.id in callIds)
                return PrepareResult.Rejected(duplicateOutcome(call))
            val host = authority.host()
            val config = authority.configuration()
            val currentRecord = authority.attempt(bound.host.attemptId)
            if (currentRecord == null || currentRecord.host != bound.host || host != bound.host)
                return PrepareResult.Rejected(rejected(call, ToolAccessReason.CONTEXT_INVALIDATED, removeClaim = false))
            if (config != bound.configuration)
                return PrepareResult.Rejected(rejected(call, ToolAccessReason.CONFIGURATION_CHANGED, removeClaim = false))
            val definition = byId[call.toolId]
                ?: return PrepareResult.Rejected(rejected(call, ToolAccessReason.UNKNOWN_TOOL, removeClaim = false))
            if (call.toolId !in allowed || call.toolId !in authority.grantedTools())
                return PrepareResult.Rejected(rejected(call, ToolAccessReason.PERMISSION, removeClaim = false))
            val safe = try {
                call.copy(arguments = call.arguments.mapValues { deepCopy(it.value) })
            } catch (_: InvalidJsonValue) {
                return PrepareResult.Rejected(rejected(call, ToolAccessReason.INVALID_ARGUMENTS, removeClaim = false))
            }
            if (!valid(safe.arguments, definition.spec))
                return PrepareResult.Rejected(rejected(call, ToolAccessReason.INVALID_ARGUMENTS, removeClaim = false))
            PrepareResult.Ready(safe, definition)
        }

        private fun claim(prepared: PrepareResult.Ready): ToolAccessOutcome? {
            if (state == ToolSessionState.CLOSED || cancelled || closing)
                return rejected(prepared.call, ToolAccessReason.CANCELLED, removeClaim = false)
            if (prepared.call.id in callIds)
                return duplicateOutcome(prepared.call)
            val host = authority.host()
            val config = authority.configuration()
            val currentRecord = authority.attempt(bound.host.attemptId)
            if (currentRecord == null || currentRecord.host != bound.host || host != bound.host)
                return rejected(prepared.call, ToolAccessReason.CONTEXT_INVALIDATED, removeClaim = false)
            if (config != bound.configuration)
                return rejected(prepared.call, ToolAccessReason.CONFIGURATION_CHANGED, removeClaim = false)
            if (prepared.call.toolId !in authority.grantedTools())
                return rejected(prepared.call, ToolAccessReason.PERMISSION, removeClaim = false)
            callIds += prepared.call.id
            state = ToolSessionState.ACTIVE
            return null
        }

        private fun executeClaimed(prepared: PrepareResult.Ready): ToolAccessOutcome {
            if (cancelled || closing)
                return rejected(prepared.call, ToolAccessReason.CANCELLED, removeClaim = true)
            val secret = try {
                prepared.definition.credentialRef?.let { credentials.resolve(it) }
            } catch (_: Throwable) {
                synchronized(this) { callIds.remove(prepared.call.id) }
                auditRows += row(prepared.call, bound, ToolAccessStatus.FAILED,
                    ToolAccessReason.EFFECT_FAILED, ToolEffectState.NOT_STARTED, null)
                return ToolAccessOutcome(prepared.call.id, ToolAccessStatus.FAILED,
                    ToolAccessReason.EFFECT_FAILED, null, ToolEffectState.NOT_STARTED, "credential_failed")
            }
            if (cancelled || closing)
                return rejected(prepared.call, ToolAccessReason.CANCELLED, removeClaim = true)
            val reply = try {
                effects.execute(ToolEffectInvocation(prepared.call, bound.host, secret))
            } catch (_: Throwable) {
                return synchronized(this) {
                    recordOutcome(prepared.call, ToolAccessStatus.FAILED, ToolAccessReason.EFFECT_FAILED,
                        null, ToolEffectState.UNKNOWN, null, "effect_unknown")
                }
            }
            val safeReceipt = redact(reply.effectReceipt, secret)
            val safeResult = redact(reply.result, secret)
            synchronized(this) {
                if (cancelled || closing) {
                    return recordOutcome(prepared.call, ToolAccessStatus.FAILED, ToolAccessReason.CANCELLED,
                        null, ToolEffectState.COMMITTED, safeReceipt, "cancelled")
                }
                val after = authority.host()
                val afterConfig = authority.configuration()
                val afterRecord = authority.attempt(bound.host.attemptId)
                val afterGranted = authority.grantedTools()
                val invalidated = after != bound.host || afterRecord == null ||
                    afterRecord.host != bound.host || prepared.definition.id !in afterGranted
                if (invalidated) {
                    return recordOutcome(prepared.call, ToolAccessStatus.FAILED,
                        ToolAccessReason.CONTEXT_INVALIDATED, null, ToolEffectState.COMMITTED,
                        safeReceipt, "context_invalidated")
                }
                if (afterConfig != bound.configuration) {
                    return recordOutcome(prepared.call, ToolAccessStatus.FAILED,
                        ToolAccessReason.CONFIGURATION_CHANGED, null, ToolEffectState.COMMITTED,
                        safeReceipt, "configuration_changed")
                }
                return recordOutcome(prepared.call, ToolAccessStatus.SUCCEEDED, null,
                    safeResult, ToolEffectState.COMMITTED, safeReceipt, null)
            }
        }

        private fun duplicateOutcome(call: ToolAccessCall): ToolAccessOutcome {
            val prior = callOutcomes[call.id]
            val effect = prior?.effect ?: ToolEffectState.IN_FLIGHT
            val reason = if (effect == ToolEffectState.UNKNOWN) ToolAccessReason.EFFECT_FAILED
                else ToolAccessReason.INVALID_ARGUMENTS
            val rawErrorCode = when (effect) {
                ToolEffectState.UNKNOWN -> "effect_unknown"
                ToolEffectState.IN_FLIGHT -> "call_in_flight"
                ToolEffectState.COMMITTED -> "duplicate_call"
                ToolEffectState.NOT_STARTED -> "duplicate_call"
            }
            auditRows += row(call, bound, ToolAccessStatus.FAILED, reason, effect, callReceipts[call.id])
            return ToolAccessOutcome(call.id, ToolAccessStatus.FAILED, reason, null, effect, rawErrorCode)
        }

        private fun recordOutcome(call: ToolAccessCall, status: ToolAccessStatus, reason: ToolAccessReason?,
                                  result: String?, effect: ToolEffectState, receipt: String?,
                                  rawErrorCode: String?): ToolAccessOutcome {
            val outcome = ToolAccessOutcome(call.id, status, reason, result, effect, rawErrorCode)
            callOutcomes[call.id] = outcome
            if (receipt == null) callReceipts.remove(call.id) else callReceipts[call.id] = receipt
            auditRows += row(call, bound, status, reason, effect, receipt)
            return outcome
        }

        private fun rejected(call: ToolAccessCall, reason: ToolAccessReason, removeClaim: Boolean): ToolAccessOutcome {
            if (removeClaim) synchronized(this) { callIds.remove(call.id) }
            auditRows += row(call, bound, ToolAccessStatus.FAILED, reason, ToolEffectState.NOT_STARTED, null)
            return ToolAccessOutcome(call.id, ToolAccessStatus.FAILED, reason, null,
                ToolEffectState.NOT_STARTED, reason.name.lowercase())
        }
    }

    private fun row(call: ToolAccessCall, host: ToolAccessContext, status: ToolAccessStatus,
                    reason: ToolAccessReason?, effect: ToolEffectState, receipt: String?) =
        ToolAuditRecord(call.id, call.toolId, host.host.actor, host.host.attemptId, host.host.generation,
            host.host.grantRevision, host.configuration.revision, status, reason, effect, receipt)

    private fun allows(host: ToolAccessHost, definition: ToolManifest, granted: Set<String>): Boolean =
        host.actor in definition.actors &&
            host.executionProfile in definition.executionProfiles &&
            definition.resourceScopes.any { it in host.resourceScope } &&
            host.stage in definition.stages &&
            definition.id in granted

    private fun validSchema(spec: ToolSpec): Boolean = try {
        val parameters = spec.toJson().getJSONObject("function").optJSONObject("parameters")
        ToolArguments.checkSchema(parameters)
        true
    } catch (_: Throwable) {
        false
    }

    private class InvalidJsonValue : RuntimeException()

    private fun deepCopy(value: Any?): Any? = when {
        value == null -> null
        value === JSONObject.NULL -> JSONObject.NULL
        value is String || value is Number || value is Boolean -> value
        value is Map<*, *> -> value.entries.associate { (k, v) ->
            if (k !is String) throw InvalidJsonValue()
            k to deepCopy(v)
        }
        value is List<*> -> value.map { deepCopy(it) }
        value is JSONObject -> value.keys().asSequence().associateWith { deepCopy(value.opt(it)) }
        value is JSONArray -> (0 until value.length()).map { deepCopy(value.opt(it)) }
        value is Array<*> -> value.map { deepCopy(it) }
        value is IntArray -> value.toList()
        value is LongArray -> value.toList()
        value is DoubleArray -> value.toList()
        value is BooleanArray -> value.toList()
        else -> throw InvalidJsonValue()
    }

    private fun jsonValue(value: Any?): Any? = when {
        value == null -> JSONObject.NULL
        value === JSONObject.NULL -> JSONObject.NULL
        value is Map<*, *> -> JSONObject().apply {
            value.forEach { (name, item) -> put(name.toString(), jsonValue(item)) }
        }
        value is List<*> -> JSONArray().apply { value.forEach { put(jsonValue(it)) } }
        value is Array<*> -> JSONArray().apply { value.forEach { put(jsonValue(it)) } }
        value is JSONObject -> JSONObject(value.toString())
        value is JSONArray -> JSONArray(value.toString())
        else -> value
    }

    private fun redact(text: String?, secret: String?): String? =
        if (text == null || secret.isNullOrBlank()) text else text.replace(secret, "<redacted>")

    private fun valid(arguments: Map<String, Any?>, spec: ToolSpec): Boolean {
        return try {
            val value = JSONObject()
            arguments.forEach { (name, item) -> value.put(name, jsonValue(item)) }
            val parameters = spec.toJson().getJSONObject("function").optJSONObject("parameters")
            ToolArguments.checkSchema(parameters)
            ToolArguments.validate(parameters, value, spec.name)
            true
        } catch (_: Throwable) {
            false
        }
    }
}

private sealed interface PrepareResult {
    data class Ready(val call: ToolAccessCall, val definition: ToolManifest) : PrepareResult
    data class Rejected(val outcome: ToolAccessOutcome) : PrepareResult
}
