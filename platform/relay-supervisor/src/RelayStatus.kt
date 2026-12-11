package com.mindtravel.reduction.platform.relaysupervisor

import com.mindtravel.reduction.runtime.api.io.SavePolicy
import com.mindtravel.reduction.runtime.api.io.UserFile
import org.json.JSONObject
import java.nio.file.Path
import java.time.Instant

/** The child's last exit, as recorded by the supervisor that observed it. */
data class ChildExit(
    val at: Instant,
    val code: Int?,
    val error: String?,
)

/**
 * One child's state in `status.json`. [state] is `absent`, `running`, `ready` or `exited`.
 * [pid] and [startedAt] keep the last launched process so a reader can tell restarts apart.
 */
data class ChildStatus(
    val state: String = STATE_ABSENT,
    val pid: Long? = null,
    val startedAt: Instant? = null,
    val starts: Int = 0,
    val lastExit: ChildExit? = null,
) {
    companion object {
        const val STATE_ABSENT = "absent"
        const val STATE_RUNNING = "running"
        const val STATE_READY = "ready"
        const val STATE_EXITED = "exited"

        val STATES = setOf(STATE_ABSENT, STATE_RUNNING, STATE_READY, STATE_EXITED)
        val ABSENT = ChildStatus()
    }
}

data class SupervisorStatus(
    val pid: Long,
    val startedAt: Instant,
)

/**
 * What `--operation Status` prints and what the running supervisor keeps in
 * `public-sync/status.json`. This is a report only: `children.json` remains the sole source
 * of truth for stale-child cleanup, because a status file is allowed to lag an exit.
 */
data class RelayStatus(
    val desired: RelayIntent.Desired = RelayIntent.Desired.Stopped,
    val paused: Boolean = false,
    val supervisor: SupervisorStatus? = null,
    val listener: ChildStatus = ChildStatus.ABSENT,
    val tunnel: ChildStatus = ChildStatus.ABSENT,
    val sourceAddress: String? = null,
)

/**
 * The running supervisor regenerates this file on every change. Reads never change it.
 * `BackupThenOverwrite` is right because the file is disposable state, not credentials.
 */
class RelayStatusStore(installDir: Path) {
    val file: Path = installDir.toAbsolutePath().normalize()
        .resolve("public-sync")
        .resolve(FILE_NAME)

    private val declaration = UserFile<RelayStatus>(
        name = FILE_NAME,
        writes = SCHEMA,
        reads = SCHEMA..SCHEMA,
        default = { RelayStatus() },
        parse = ::parseRelayStatus,
        render = ::renderRelayStatus,
        onUnreadableSave = SavePolicy.BackupThenOverwrite,
    )

    fun read(): RelayStatus = declaration.read(file.toFile())

    fun write(status: RelayStatus) = declaration.save(file.toFile(), status)

    companion object {
        const val FILE_NAME = "status.json"
        const val SCHEMA = 1
    }
}

/**
 * Read the persisted status and decide whether a supervisor still owns the installation.
 * A stale file is never trusted once the lock can be taken: the supervisor is null and both
 * children are reported absent.
 */
fun readStatus(installDir: Path): RelayStatus {
    val stored = RelayStatusStore(installDir).read()
    val lock = SupervisorLock.tryAcquire(installDir)
    if (lock == null) return stored
    return try {
        stored.copy(
            supervisor = null,
            listener = ChildStatus.ABSENT,
            tunnel = ChildStatus.ABSENT,
        )
    } finally {
        lock.close()
    }
}

/** One JSON line for the CLI; the file itself is pretty-printed by [UserFile]. */
internal fun statusJson(status: RelayStatus): JSONObject =
    renderRelayStatus(status).put("schema", RelayStatusStore.SCHEMA)

private val BEARER_TOKEN = Regex("Bearer\\s+\\S+", RegexOption.IGNORE_CASE)

/**
 * The last stderr line, with any bearer credential removed and bounded for the status file.
 * The child processes do not print tokens, but a future one might; status is read by tools.
 */
internal fun sanitizedExitError(line: String?): String? {
    val text = line?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return text.replace(BEARER_TOKEN, "Bearer ***").take(MAX_ERROR_CHARS)
}

internal const val MAX_ERROR_CHARS = 300

internal fun parseRelayStatus(json: JSONObject): RelayStatus {
    val desiredName = json.optString("desired", RelayIntent.Desired.Stopped.name)
    val desired = RelayIntent.Desired.entries.firstOrNull { it.name == desiredName }
        ?: throw IllegalArgumentException("Invalid relay status desired state: $desiredName")
    val supervisor = json.optJSONObject("supervisor")?.let { value ->
        val pid = value.optLong("pid", -1)
        if (pid <= 0) {
            null
        } else {
            SupervisorStatus(pid, instant(value, "startedAt") ?: Instant.EPOCH)
        }
    }
    return RelayStatus(
        desired = desired,
        paused = json.optBoolean("paused", false),
        supervisor = supervisor,
        listener = parseChildStatus(json.optJSONObject("listener")),
        tunnel = parseChildStatus(json.optJSONObject("tunnel")),
        sourceAddress = stringValue(json, "sourceAddress"),
    )
}

private fun parseChildStatus(value: JSONObject?): ChildStatus {
    if (value == null) return ChildStatus.ABSENT
    val stateName = value.optString("state", ChildStatus.STATE_ABSENT)
    if (stateName !in ChildStatus.STATES) {
        throw IllegalArgumentException("Invalid relay child state: $stateName")
    }
    val pid = if (value.has("pid") && !value.isNull("pid")) {
        value.optLong("pid", -1).takeIf { it > 0 }
    } else {
        null
    }
    val exit = value.optJSONObject("lastExit")?.let { lastExit ->
        ChildExit(
            at = instant(lastExit, "at") ?: Instant.EPOCH,
            code = if (lastExit.has("code") && !lastExit.isNull("code")) {
                lastExit.optInt("code")
            } else {
                null
            },
            error = stringValue(lastExit, "error"),
        )
    }
    return ChildStatus(
        state = stateName,
        pid = pid,
        startedAt = instant(value, "startedAt"),
        starts = value.optInt("starts", 0).coerceAtLeast(0),
        lastExit = exit,
    )
}

internal fun renderRelayStatus(status: RelayStatus): JSONObject = JSONObject()
    .put("desired", status.desired.name)
    .put("paused", status.paused)
    .put(
        "supervisor",
        status.supervisor?.let { supervisor ->
            JSONObject()
                .put("pid", supervisor.pid)
                .put("startedAt", supervisor.startedAt.toString())
        } ?: JSONObject.NULL,
    )
    .put("listener", renderChildStatus(status.listener))
    .put("tunnel", renderChildStatus(status.tunnel))
    .put("sourceAddress", status.sourceAddress ?: JSONObject.NULL)

private fun renderChildStatus(child: ChildStatus): JSONObject = JSONObject()
    .put("state", child.state)
    .put("pid", child.pid ?: JSONObject.NULL)
    .put("startedAt", child.startedAt?.toString() ?: JSONObject.NULL)
    .put("starts", child.starts)
    .put("lastExit", child.lastExit?.let { exit ->
        JSONObject()
            .put("at", exit.at.toString())
            .put("code", exit.code ?: JSONObject.NULL)
            .put("error", exit.error ?: JSONObject.NULL)
    } ?: JSONObject.NULL)

private fun instant(json: JSONObject, key: String): Instant? {
    val text = stringValue(json, key) ?: return null
    return try {
        Instant.parse(text)
    } catch (_: Exception) {
        null
    }
}

private fun stringValue(json: JSONObject, key: String): String? {
    if (!json.has(key) || json.isNull(key)) return null
    return json.optString(key, "").takeIf(String::isNotEmpty)
}
