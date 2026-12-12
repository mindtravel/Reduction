package com.mindtravel.reduction.plugin.harness.legacy.host.management

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.objects


import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** One stable subject that a host-issued management command may address. */
enum class ManagementTargetKind(val wire: String) {
    TASK("task"),
    ORDER("order"),
    QUESTION("question");

    companion object {
        fun parse(value: String): ManagementTargetKind =
            entries.firstOrNull { it.wire == value } ?: throw ManagementDeniedException("未知管理对象类型：$value")
    }
}

/** A target identity frozen by the host. Display fields never participate in identity. */
data class ManagementTarget(
    val kind: ManagementTargetKind,
    val owner: String,
    val project: String,
    val scope: String,
    val id: String,
    val version: String,
    val epoch: Int? = null,
    val sourceVersion: String? = null,
    val questionKind: String? = null,
    val ownerRef: String? = null,
    val label: String = "",
    val prompt: String = "",
    val createdAt: Long = 0L
) {
    /** Stable key used by owner receipts and the coordination journal. */
    val key: String get() = listOf(
        kind.wire, owner, project, scope, id, version,
        epoch?.toString().orEmpty(), sourceVersion.orEmpty(), questionKind.orEmpty(), ownerRef.orEmpty()
    ).joinToString("\u0000")

    fun identityJson(): JSONObject = JSONObject()
        .put("kind", kind.wire)
        .put("owner", owner)
        .put("project", project)
        .put("scope", scope)
        .put("id", id)
        .put("version", version)
        .putOpt("epoch", epoch)
        .putOpt("sourceVersion", sourceVersion)
        .putOpt("questionKind", questionKind)
        .putOpt("ownerRef", ownerRef)

    fun toJson(): JSONObject = identityJson()
        .put("label", label)
        .put("prompt", prompt)
        .put("createdAt", createdAt)

    companion object {
        fun fromJson(value: JSONObject): ManagementTarget = ManagementTarget(
            kind = ManagementTargetKind.parse(value.getString("kind")),
            owner = value.optString("owner"),
            project = value.optString("project"),
            scope = value.optString("scope"),
            id = value.getString("id"),
            version = value.getString("version"),
            epoch = value.optIntOrNull("epoch"),
            sourceVersion = value.optStringOrNull("sourceVersion"),
            questionKind = value.optStringOrNull("questionKind"),
            ownerRef = value.optStringOrNull("ownerRef"),
            label = value.optString("label"),
            prompt = value.optString("prompt"),
            createdAt = value.optLong("createdAt", 0L)
        )
    }
}

/** An owner-independent action. The host grants these; a model request cannot grant itself any. */
enum class ManagementAction(val wire: String) {
    QUESTION_ARCHIVE("question.archive"),
    QUESTION_RESTORE("question.restore"),
    TASK_CANCEL("task.cancel"),
    TASK_RESUME("task.resume"),
    TASK_ARCHIVE("task.archive");

    companion object {
        fun parse(value: String): ManagementAction =
            entries.firstOrNull { it.wire == value } ?: throw ManagementDeniedException("不支持的管理动作：$value")
    }
}

enum class ManagementCapability { LIST, READ, MANAGE, OPERATION }

/**
 * Host-issued scope for one management caller. `bindings` maps a project to the exact
 * workspace roots the caller may address. An empty project name is the global question
 * scope and requires `global = true`.
 */
data class ManagementAuthorization(
    val principal: String,
    val role: String,
    val global: Boolean,
    val bindings: Map<String, Set<String>>,
    val capabilities: Set<ManagementCapability>,
    val actions: Set<ManagementAction>,
    val epoch: Long,
    val deviceId: String? = null
) {
    fun isManager(): Boolean = role == "chief" || role == "host"

    fun permits(capability: ManagementCapability): Boolean = isManager() && capability in capabilities

    fun approves(action: ManagementAction): Boolean = isManager() && action in actions

    fun covers(project: String, scope: String): Boolean {
        if (!isManager()) return false
        if (project.isEmpty()) return global
        if (global) return true
        val scopes = bindings[project] ?: return false
        return scope in scopes
    }

    fun covers(target: ManagementTarget): Boolean = covers(target.project, target.scope)

    fun allows(action: ManagementAction, target: ManagementTarget): Boolean =
        approves(action) && covers(target)

    fun toJson(): JSONObject {
        val scopes = JSONObject()
        for ((project, values) in bindings.toSortedMap()) scopes.put(project, JSONArray(values.sorted()))
        return JSONObject().put("principal", principal).put("role", role).put("global", global)
            .put("bindings", scopes).put("capabilities", JSONArray(capabilities.map { it.name }))
            .put("actions", JSONArray(actions.map { it.wire })).put("epoch", epoch)
            .putOpt("deviceId", deviceId)
    }

    companion object {
        fun fromJson(value: JSONObject): ManagementAuthorization {
            val bindingsJson = value.optJSONObject("bindings") ?: JSONObject()
            val bindings = bindingsJson.keySet().associateWith { project ->
                val array = bindingsJson.optJSONArray(project) ?: JSONArray()
                (0 until array.length()).map { array.getString(it) }.toSet()
            }
            val capabilityArray = value.optJSONArray("capabilities") ?: JSONArray()
            val capabilities = (0 until capabilityArray.length())
                .map { runCatching { ManagementCapability.valueOf(capabilityArray.getString(it)) }.getOrNull() }
                .filterNotNull().toSet()
            val actionArray = value.optJSONArray("actions") ?: JSONArray()
            val actions = (0 until actionArray.length())
                .mapNotNull { runCatching { ManagementAction.parse(actionArray.getString(it)) }.getOrNull() }.toSet()
            return ManagementAuthorization(
                principal = value.optString("principal"),
                role = value.optString("role"),
                global = value.optBoolean("global"),
                bindings = bindings,
                capabilities = capabilities,
                actions = actions,
                epoch = value.optLong("epoch", 0L),
                deviceId = value.optStringOrNull("deviceId")
            )
        }
    }
}

/** The fixed, replayable selection persisted before the first owner transaction runs. */
data class SelectionSnapshot(
    val operationId: String,
    val action: ManagementAction,
    val targets: List<ManagementTarget>,
    val keep: List<ManagementTarget>,
    val parameters: Map<String, String>,
    val created: Long,
    val authorization: ManagementAuthorization? = null
) {
    fun digest(): String {
        val keepKeys = keep.map { it.key }.sorted()
        val params = JSONObject()
        for (key in parameters.keys.sorted()) params.put(key, parameters.getValue(key))
        val material = JSONObject().put("action", action.wire)
            .put("targets", JSONArray(targets.map { it.identityJson() }))
            .put("keep", JSONArray(keepKeys))
            .put("parameters", params)
        val bytes = MessageDigest.getInstance("SHA-256").digest(material.toString().toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun toJson(): JSONObject {
        val params = JSONObject()
        for (key in parameters.keys.sorted()) params.put(key, parameters.getValue(key))
        return JSONObject().put("operationId", operationId).put("action", action.wire)
            .put("targets", JSONArray(targets.map { it.toJson() }))
            .put("keep", JSONArray(keep.map { it.toJson() }))
            .put("parameters", params).put("created", created)
            .putOpt("authorization", authorization?.toJson())
    }

    companion object {
        fun fromJson(value: JSONObject): SelectionSnapshot {
            val targetArray = value.optJSONArray("targets") ?: JSONArray()
            val keepArray = value.optJSONArray("keep") ?: JSONArray()
            val paramsJson = value.optJSONObject("parameters") ?: JSONObject()
            val parameters = paramsJson.keySet().associateWith { paramsJson.optString(it) }
            return SelectionSnapshot(
                operationId = value.getString("operationId"),
                action = ManagementAction.parse(value.getString("action")),
                targets = targetArray.objects().map { ManagementTarget.fromJson(it) },
                keep = keepArray.objects().map { ManagementTarget.fromJson(it) },
                parameters = parameters,
                created = value.optLong("created", 0L),
                authorization = value.optJSONObject("authorization")?.let { ManagementAuthorization.fromJson(it) }
            )
        }
    }
}

data class ManageCommand(
    val operationId: String,
    val action: ManagementAction,
    val targets: List<ManagementTarget>,
    val keep: List<ManagementTarget> = emptyList(),
    val parameters: Map<String, String> = emptyMap()
)

/**
 * One host-issued management invocation: the exact operation identity together with the
 * authorization, role, scope binding and self exclusion that the owner must recheck. A model
 * cannot construct a wider grant here; it can only carry the host-issued one.
 */
data class TaskManagement(
    val operationId: String,
    val action: ManagementAction,
    val authorization: ManagementAuthorization,
    val targets: List<ManagementTarget>,
    val keep: List<ManagementTarget> = emptyList(),
    val parameters: Map<String, String> = emptyMap()
) {
    val role: String get() = authorization.role
    val scope: Map<String, Set<String>> get() = authorization.bindings
    val owner: Set<String> get() = targets.map { it.owner }.toSet()
    val binding: Map<String, Set<String>> get() = authorization.bindings
    val grant: Set<ManagementAction> get() = authorization.actions
    val revoked: Boolean get() = !authorization.isManager() || authorization.actions.isEmpty()

    /** The management operation itself is never a target of its own batch. */
    val self: String get() = "management:$operationId"

    fun command(): ManageCommand = ManageCommand(operationId, action, targets, keep, parameters)

    fun snapshot(created: Long = System.currentTimeMillis()): SelectionSnapshot = SelectionSnapshot(
        operationId = operationId,
        action = action,
        targets = targets,
        keep = keep,
        parameters = parameters,
        created = created,
        authorization = authorization
    )
}

enum class OperationState(val wire: String) {
    REQUESTED("requested"),
    PREPARED("prepared"),
    APPLYING("applying"),
    RECONCILING("reconciling"),
    PAUSED("paused"),
    REJECTED("rejected"),
    SETTLED("settled");

    companion object {
        fun parse(value: String): OperationState = entries.firstOrNull { it.wire == value } ?: REQUESTED
    }
}

enum class ReceiptResult(val wire: String) {
    APPLIED("applied"),
    ALREADY_APPLIED("already_applied"),
    STALE("stale"),
    DENIED("denied"),
    FAILED("failed");

    companion object {
        fun parse(value: String): ReceiptResult = entries.firstOrNull { it.wire == value } ?: FAILED
    }
}

enum class CancellationObservation(val wire: String) {
    AWAITING("awaiting"),
    STOPPED("stopped"),
    UNKNOWN("unknown");

    companion object {
        fun parse(value: String): CancellationObservation = entries.firstOrNull { it.wire == value } ?: AWAITING
    }
}

/**
 * Cancellation evidence is deliberately split: submitting a request is not proof that an
 * owner returned, that a workload stopped, or that externally visible effects are known.
 */
data class CancellationFacts(
    val requestId: String?,
    val requestSubmitted: Boolean,
    val ownerReturned: Boolean,
    val workloadStopped: Boolean,
    val effectKnown: Boolean,
    val observation: CancellationObservation
) {
    fun toJson(): JSONObject = JSONObject().putOpt("requestId", requestId)
        .put("requestSubmitted", requestSubmitted).put("ownerReturned", ownerReturned)
        .put("workloadStopped", workloadStopped).put("effectKnown", effectKnown)
        .put("observation", observation.wire)

    companion object {
        fun fromJson(value: JSONObject): CancellationFacts = CancellationFacts(
            requestId = value.optStringOrNull("requestId"),
            requestSubmitted = value.optBoolean("requestSubmitted"),
            ownerReturned = value.optBoolean("ownerReturned"),
            workloadStopped = value.optBoolean("workloadStopped"),
            effectKnown = value.optBoolean("effectKnown"),
            observation = CancellationObservation.parse(value.optString("observation", "awaiting"))
        )
    }
}

/** One owner response for one frozen target. Receipts are append-only facts. */
data class ItemReceipt(
    val operationId: String,
    val targetKey: String,
    val target: ManagementTarget,
    val action: ManagementAction,
    val inputVersion: String,
    val committedVersion: String?,
    val result: ReceiptResult,
    val observation: CancellationObservation? = null,
    val cancellation: CancellationFacts? = null,
    val detail: String = "",
    val at: Long
) {
    fun toJson(): JSONObject = JSONObject().put("operationId", operationId)
        .put("targetKey", targetKey).put("target", target.toJson()).put("action", action.wire)
        .put("inputVersion", inputVersion).putOpt("committedVersion", committedVersion)
        .put("result", result.wire).putOpt("observation", observation?.wire)
        .putOpt("cancellation", cancellation?.toJson()).put("detail", detail).put("at", at)

    fun summaryJson(): JSONObject = JSONObject().put("targetKey", targetKey).put("kind", target.kind.wire)
        .put("project", target.project).put("scope", target.scope).put("id", target.id)
        .put("action", action.wire).put("result", result.wire)
        .putOpt("observation", observation?.wire).put("detail", detail).put("at", at)

    companion object {
        fun fromJson(value: JSONObject): ItemReceipt = ItemReceipt(
            operationId = value.optString("operationId"),
            targetKey = value.optString("targetKey"),
            target = ManagementTarget.fromJson(value.getJSONObject("target")),
            action = ManagementAction.parse(value.getString("action")),
            inputVersion = value.optString("inputVersion"),
            committedVersion = value.optStringOrNull("committedVersion"),
            result = ReceiptResult.parse(value.optString("result", "failed")),
            observation = value.optStringOrNull("observation")?.let(CancellationObservation::parse),
            cancellation = value.optJSONObject("cancellation")?.let(CancellationFacts::fromJson),
            detail = value.optString("detail"),
            at = value.optLong("at", 0L)
        )
    }
}

data class OperationView(
    val operationId: String,
    val action: ManagementAction,
    val state: OperationState,
    val targetCount: Int,
    val items: List<ItemReceipt>,
    val stopReason: String? = null,
    val liveCancellations: Map<String, CancellationFacts> = emptyMap()
) {
    fun counts(): Map<ReceiptResult, Int> =
        ReceiptResult.entries.associateWith { result -> items.count { it.result == result } }

    fun toJson(): JSONObject {
        val counts = JSONObject()
        for ((result, count) in counts()) counts.put(result.wire, count)
        val observations = JSONObject()
        for ((key, facts) in liveCancellations) observations.put(key, facts.toJson())
        val summary = JSONObject().put("targetCount", targetCount).put("unprocessed", targetCount - items.size)
            .put("counts", counts).put("distinctTargets", items.map { it.targetKey }.distinct().size)
            .put("stopReason", stopReason ?: JSONObject.NULL)
        if (action == ManagementAction.TASK_CANCEL) {
            val effective = items.map { it.targetKey to (liveCancellations[it.targetKey] ?: it.cancellation) }
            summary.put("requested", effective.count { (_, facts) -> facts?.requestSubmitted == true })
                .put("awaitingStop", effective.count { (_, facts) -> facts?.observation == CancellationObservation.AWAITING })
                .put("stopped", effective.count { (_, facts) -> facts?.observation == CancellationObservation.STOPPED })
                .put("effectUnknown", effective.count { (_, facts) ->
                    facts != null && (facts.observation == CancellationObservation.UNKNOWN || !facts.effectKnown)
                })
        }
        return JSONObject().put("operationId", operationId).put("action", action.wire)
            .put("state", state.wire).put("summary", summary)
            .put("items", JSONArray(items.map { it.toJson() }))
            .put("liveCancellations", observations)
    }
}

data class TaskListRequest(
    val view: String = "all",
    val kinds: Set<ManagementTargetKind> = ManagementTargetKind.entries.toSet(),
    val project: String? = null,
    val limit: Int = 50,
    val cursor: String? = null
)

data class ManagementListPage(
    val items: JSONArray,
    val nextCursor: String?,
    val total: Int
) {
    fun toJson(): JSONObject = JSONObject().put("items", items)
        .put("nextCursor", nextCursor ?: JSONObject.NULL).put("total", total)
}

class ManagementDeniedException(message: String) : IllegalArgumentException(message)
class ManagementStaleException(message: String) : IllegalStateException(message)
class ManagementConflictException(message: String) : IllegalArgumentException(message)

internal fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return getString(key)
}

internal fun JSONObject.optIntOrNull(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    return getInt(key)
}
