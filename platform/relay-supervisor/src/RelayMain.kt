package com.mindtravel.reduction.platform.relaysupervisor

import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    exitProcess(runMain(args))
}

fun runMain(args: Array<String>): Int = try {
    val parsed = parseArguments(args)
    when (val operation = parsed.operation) {
        null -> runSupervisor(requireInstallDir(parsed))
        "Inspect" -> inspect(requireInstallDir(parsed))
        "Status" -> status(requireInstallDir(parsed))
        "SourceAddress" -> sourceAddress(parsed.interfaceAlias)
        else -> applyOperation(
            requireInstallDir(parsed),
            operation,
            parsed.pauseToken ?: "",
            parsed.runtimePath,
        )
    }
} catch (error: Exception) {
    System.err.println("relay-supervisor: ${error.message ?: error.javaClass.simpleName}")
    1
}

private data class Arguments(
    val installDir: Path?,
    val operation: String?,
    val pauseToken: String?,
    val runtimePath: String?,
    val interfaceAlias: String?,
)

private fun requireInstallDir(arguments: Arguments): Path =
    arguments.installDir ?: throw IllegalArgumentException("Missing --install-dir")

private fun parseArguments(args: Array<String>): Arguments {
    var installDir: Path? = null
    var operation: String? = null
    var pauseToken: String? = null
    var runtimePath: String? = null
    var interfaceAlias: String? = null
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        fun value(): String {
            if (index + 1 >= args.size) throw IllegalArgumentException("Missing value for $argument")
            return args[++index]
        }
        when (argument) {
            "--install-dir" -> installDir = Paths.get(value())
            "--operation" -> operation = value()
            "--pause-token" -> pauseToken = value()
            "--runtime-path" -> runtimePath = value()
            "--interface-alias" -> interfaceAlias = value()
            else -> throw IllegalArgumentException("Unknown argument: $argument")
        }
        index++
    }
    if (operation != null &&
        operation !in setOf(
            "Start", "Stop", "Pause", "Resume", "Runtime", "Remove",
            "Inspect", "Status", "SourceAddress",
        )
    ) {
        throw IllegalArgumentException("Unknown operation: $operation")
    }
    if (operation == "SourceAddress") {
        if (interfaceAlias.isNullOrBlank()) throw IllegalArgumentException("Missing --interface-alias")
    } else if (installDir == null) {
        throw IllegalArgumentException("Missing --install-dir")
    }
    if (operation == "Runtime" && runtimePath == null) {
        throw IllegalArgumentException("Missing --runtime-path")
    }
    return Arguments(
        installDir?.toAbsolutePath()?.normalize(),
        operation,
        pauseToken,
        runtimePath?.let { Paths.get(it).toAbsolutePath().normalize().toString() },
        interfaceAlias,
    )
}

private fun inspect(installDir: Path): Int {
    val intent = FileIntentSource(installDir).read()
    println(stateJson("inspected", intent))
    return 0
}

/** One line of persisted supervisor state; never asks the running process directly. */
private fun status(installDir: Path): Int {
    println(statusJson(readStatus(installDir)).toString())
    return 0
}

/** One line of JSON so the Windows acceptance check can compare with `Get-NetIPAddress`. */
private fun sourceAddress(interfaceAlias: String?): Int {
    val alias = interfaceAlias ?: throw IllegalArgumentException("Missing --interface-alias")
    val address = platformSourceAddressLookup(alias).sourceAddress()
    val encoded = if (address == null) "null" else JSONObject.quote(address)
    println("{\"sourceAddress\":$encoded}")
    return 0
}

private fun applyOperation(
    installDir: Path,
    name: String,
    pauseToken: String,
    runtimePath: String?,
): Int {
    val source = FileIntentSource(installDir)
    val stored = source.read()
    // A caller may hand a new runtime receipt to any operation, exactly like the old
    // owner.ps1 did before it wrote the intent. Keeping it in this one writer avoids a
    // second implementation that could race the supervisor.
    val intent = if (runtimePath != null && name != "Runtime") {
        stored.copy(runtime = runtimePath)
    } else {
        stored
    }
    val operation = when (name) {
        "Start" -> Operation.Start
        "Stop" -> Operation.Stop
        "Pause" -> Operation.Pause(pauseToken)
        "Resume" -> Operation.Resume(pauseToken)
        "Runtime" -> Operation.Runtime(runtimePath ?: "")
        "Remove" -> Operation.Remove
        else -> throw IllegalArgumentException("Unknown operation: $name")
    }
    return when (val result = intent.apply(operation)) {
        is IntentResult.Applied -> {
            source.write(result.intent)
            if (!result.intent.isRunning && operation !is Operation.Runtime) {
                stopRunningSupervisor(installDir, settingsFor(installDir), SystemRelayClock)
            }
            println(stateJson("applied", result.intent, operation = name))
            0
        }

        is IntentResult.Refused -> {
            println(stateJson("refused", stored, operation = name, reason = result.reason))
            2
        }
    }
}

private fun settingsFor(installDir: Path): RelaySettings {
    val file = installDir.resolve("public-sync.json")
    return if (Files.exists(file)) RelaySettings.fromFile(file) else RelaySettings()
}

private fun stateJson(
    result: String,
    intent: RelayIntent,
    operation: String? = null,
    reason: String? = null,
): String {
    val fields = mutableListOf<String>()
    fields += "\"result\":" + JSONObject.quote(result)
    if (operation != null) fields += "\"operation\":" + JSONObject.quote(operation)
    if (reason != null) fields += "\"reason\":" + JSONObject.quote(reason)
    fields += "\"schema\":" + intent.schema
    fields += "\"identity\":" + JSONObject.quote(intent.identity)
    fields += "\"desired\":" + JSONObject.quote(intent.desired.name)
    fields += "\"pause\":" + JSONObject.quote(intent.pause)
    fields += "\"completedPause\":" + JSONObject.quote(intent.completedPause)
    fields += "\"runtime\":" + JSONObject.quote(intent.runtime)
    return fields.joinToString(prefix = "{", postfix = "}", separator = ",")
}

private fun runSupervisor(installDir: Path): Int {
    val source = FileIntentSource(installDir)
    val childRecords = ChildRecordStore(installDir)
    val initial = source.read()
    val settings: RelaySettings
    val launcher: RelayLauncher
    var localPort = 0
    var listenerProbe: ListenerProbe = ListenerProbe { _, _ -> false }
    var sourceAddressLookup: SourceAddressLookup = SourceAddressLookup { null }
    if (initial.isRunning) {
        val config = RelayServiceConfig.fromFile(installDir.resolve("public-sync.json"))
        settings = config.settings
        localPort = config.localPort
        val runtimePath = initial.runtime.takeIf(String::isNotBlank)
            ?: installDir.resolve("installation.json").toString()
        val systemRoot = System.getenv("SystemRoot")
            ?: throw IllegalStateException("SystemRoot is unavailable.")
        val commands = RelayCommandBuilder(config, installDir, Paths.get(systemRoot))
        launcher = ProcessRelayLauncher(
            commands,
            runtimePath,
            listenerErrorFile = installDir.resolve("public-sync").resolve(ChildErrorLog.LISTENER_FILE_NAME),
            transportErrorFile = installDir.resolve("public-sync").resolve(ChildErrorLog.TUNNEL_FILE_NAME),
        )
        listenerProbe = SocketListenerProbe()
        sourceAddressLookup = CachingSourceAddressLookup(
            platformSourceAddressLookup(config.interfaceAlias),
            SystemRelayClock,
            settings.sourceAddressRefreshMillis,
        )
    } else {
        settings = RelaySettings()
        launcher = object : RelayLauncher {
            override fun start(child: Child, sourceAddress: String?): ChildHandle =
                throw IllegalStateException("The relay is not running.")
        }
    }
    RelaySupervisor.installShutdownHook()
    val supervisor = RelaySupervisor(
        source,
        launcher,
        SystemRelayClock,
        settings,
        localPort,
        listenerProbe,
        sourceAddressLookup,
        FileStopSignal(installDir),
        childRecords,
        RelayStatusStore(installDir),
    )
    return when (supervisor.run()) {
        SupervisorOutcome.ALREADY_RUNNING, SupervisorOutcome.STOPPED -> 0
        SupervisorOutcome.STOP_UNCONFIRMED -> 1
    }
}
