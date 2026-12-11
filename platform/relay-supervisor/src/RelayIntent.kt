package com.mindtravel.reduction.platform.relaysupervisor

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * The persisted owner intent. Field names and defaults mirror `Write-RelayOwner` /
 * `Read-RelayOwner` in `platform/windows/public-sync/owner.ps1`.
 */
data class RelayIntent(
    val desired: Desired = Desired.Stopped,
    val pause: String = "",
    val completedPause: String = "",
    val runtime: String = "",
    val identity: String = "",
    val schema: Int = 1,
) {
    enum class Desired { Running, Stopped }

    /** Running intent is effective only while no installation transaction holds a pause. */
    val isRunning: Boolean get() = desired == Desired.Running && pause.isEmpty()

    fun apply(operation: Operation): IntentResult = when (operation) {
        Operation.Start -> {
            if (pause.isNotEmpty()) {
                IntentResult.Refused("The relay is paused by an installation transaction.")
            } else {
                IntentResult.Applied(copy(desired = Desired.Running))
            }
        }

        Operation.Stop -> IntentResult.Applied(copy(desired = Desired.Stopped))

        is Operation.Pause -> when {
            !PAUSE_TOKEN.matches(operation.token) ->
                IntentResult.Refused("Relay pause belongs to another transaction.")

            pause.isNotEmpty() && pause != operation.token ->
                IntentResult.Refused("Relay pause belongs to another transaction.")

            else -> IntentResult.Applied(copy(pause = operation.token))
        }

        is Operation.Resume -> when {
            !PAUSE_TOKEN.matches(operation.token) ->
                IntentResult.Refused("Relay resume does not own this pause.")

            pause.isNotEmpty() && pause != operation.token ->
                IntentResult.Refused("Relay resume does not own this pause.")

            pause.isEmpty() && completedPause != operation.token ->
                IntentResult.Refused("Relay resume does not own this pause.")

            else -> IntentResult.Applied(copy(pause = "", completedPause = operation.token))
        }

        is Operation.Runtime -> IntentResult.Applied(copy(runtime = operation.path))

        Operation.Remove -> IntentResult.Applied(
            copy(desired = Desired.Stopped, pause = "", completedPause = ""),
        )
    }

    /** Serialise in the same field order and with the same names as `Write-RelayOwner`. */
    fun toJson(): String = buildString {
        append('{')
        append("\n    \"schema\":  ").append(schema).append(',')
        append("\n    \"identity\":  ").append(JSONObject.quote(identity)).append(',')
        append("\n    \"desired\":  ").append(JSONObject.quote(desired.name)).append(',')
        append("\n    \"pause\":  ").append(JSONObject.quote(pause)).append(',')
        append("\n    \"completedPause\":  ").append(JSONObject.quote(completedPause)).append(',')
        append("\n    \"runtime\":  ").append(JSONObject.quote(runtime))
        append("\n}")
    }

    fun toJsonObject(): JSONObject = JSONObject()
        .put("schema", schema)
        .put("identity", identity)
        .put("desired", desired.name)
        .put("pause", pause)
        .put("completedPause", completedPause)
        .put("runtime", runtime)

    companion object {
        private val PAUSE_TOKEN = Regex("^[a-f0-9]{32}$")

        fun parse(text: String): RelayIntent = fromJson(JSONObject(text))

        /** An absent owner file is Stopped with no pause. */
        fun parse(file: Path): RelayIntent {
            if (!Files.exists(file)) return RelayIntent()
            return parse(Files.readString(file, StandardCharsets.UTF_8))
        }

        fun fromJson(value: JSONObject): RelayIntent {
            val schema = intValue(value, "schema", 1)
            if (schema != 1) throw IllegalArgumentException("Invalid relay owner schema: $schema")
            val desired = when (val name = stringValue(value, "desired", "Stopped")) {
                Desired.Running.name -> Desired.Running
                Desired.Stopped.name -> Desired.Stopped
                else -> throw IllegalArgumentException("Invalid relay owner desired state: $name")
            }
            val pause = stringValue(value, "pause", "")
            if (pause.isNotEmpty() && !PAUSE_TOKEN.matches(pause)) {
                throw IllegalArgumentException("Invalid relay owner pause token")
            }
            return RelayIntent(
                desired = desired,
                pause = pause,
                completedPause = stringValue(value, "completedPause", ""),
                runtime = stringValue(value, "runtime", ""),
                identity = stringValue(value, "identity", ""),
                schema = schema,
            )
        }

        private fun stringValue(value: JSONObject, key: String, fallback: String): String {
            if (!value.has(key) || value.isNull(key)) return fallback
            return value.get(key).toString()
        }

        private fun intValue(value: JSONObject, key: String, fallback: Int): Int {
            if (!value.has(key) || value.isNull(key)) return fallback
            val number = value.get(key)
            if (number !is Number) throw IllegalArgumentException("Invalid relay owner $key: $number")
            val integral = number.toDouble()
            if (!integral.isFinite() || integral % 1.0 != 0.0) {
                throw IllegalArgumentException("Invalid relay owner $key: $number")
            }
            return integral.toInt()
        }
    }
}

sealed interface Operation {
    data object Start : Operation
    data object Stop : Operation
    data class Pause(val token: String) : Operation
    data class Resume(val token: String) : Operation
    data class Runtime(val path: String) : Operation
    data object Remove : Operation
}

typealias RelayOperation = Operation

sealed interface IntentResult {
    data class Applied(val intent: RelayIntent) : IntentResult
    data class Refused(val reason: String) : IntentResult
}

typealias RelayIntentResult = IntentResult
