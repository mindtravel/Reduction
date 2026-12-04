package com.mindtravel.reduction.platform.relaysupervisor

import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.system.exitProcess

private const val REMOTE_FORWARD_PORT = 18_782

fun main(args: Array<String>) {
    exitProcess(runMain(args))
}

fun runMain(args: Array<String>): Int = try {
    val parsed = parseArguments(args)
    when (val operation = parsed.operation) {
        null -> runSupervisor(parsed.installDir)
        "Inspect" -> inspect(parsed.installDir)
        else -> applyOperation(parsed.installDir, operation, parsed.pauseToken ?: "")
    }
} catch (error: Exception) {
    System.err.println("relay-supervisor: ${error.message ?: error.javaClass.simpleName}")
    1
}

private data class Arguments(
    val installDir: Path,
    val operation: String?,
    val pauseToken: String?,
)

private fun parseArguments(args: Array<String>): Arguments {
    var installDir: Path? = null
    var operation: String? = null
    var pauseToken: String? = null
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
            else -> throw IllegalArgumentException("Unknown argument: $argument")
        }
        index++
    }
    val directory = installDir ?: throw IllegalArgumentException("Missing --install-dir")
    if (operation != null &&
        operation !in setOf("Start", "Stop", "Pause", "Resume", "Remove", "Inspect")
    ) {
        throw IllegalArgumentException("Unknown operation: $operation")
    }
    return Arguments(directory.toAbsolutePath().normalize(), operation, pauseToken)
}

private fun inspect(installDir: Path): Int {
    val intent = FileIntentSource(installDir).read()
    println(stateJson("inspected", intent))
    return 0
}

private fun applyOperation(installDir: Path, name: String, pauseToken: String): Int {
    val source = FileIntentSource(installDir)
    val intent = source.read()
    val operation = when (name) {
        "Start" -> Operation.Start
        "Stop" -> Operation.Stop
        "Pause" -> Operation.Pause(pauseToken)
        "Resume" -> Operation.Resume(pauseToken)
        "Remove" -> Operation.Remove
        else -> throw IllegalArgumentException("Unknown operation: $name")
    }
    return when (val result = intent.apply(operation)) {
        is IntentResult.Applied -> {
            source.write(result.intent)
            println(stateJson("applied", result.intent, operation = name))
            0
        }

        is IntentResult.Refused -> {
            println(stateJson("refused", intent, operation = name, reason = result.reason))
            2
        }
    }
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
    val initial = source.read()
    val settings: RelaySettings
    val launcher: RelayLauncher
    if (initial.isRunning) {
        val configFile = installDir.resolve("public-sync.json")
        val config = RelayServiceConfig.fromFile(configFile)
        settings = config.settings
        val runtimePath = initial.runtime.takeIf(String::isNotBlank)
            ?: installDir.resolve("installation.json").toString()
        launcher = ProcessRelayLauncher(
            listenerCommand(installDir, config, runtimePath),
            tunnelCommand(config),
            installDir.resolve("public-sync").resolve("transport.err.log"),
        )
    } else {
        settings = RelaySettings()
        launcher = object : RelayLauncher {
            override fun start(child: Child): ChildHandle =
                throw IllegalStateException("The relay is not running.")
        }
    }
    RelaySupervisor.installShutdownHook()
    val supervisor = RelaySupervisor(source, launcher, SystemRelayClock, settings)
    return when (supervisor.run()) {
        SupervisorOutcome.ALREADY_RUNNING, SupervisorOutcome.STOPPED -> 0
        SupervisorOutcome.STOP_UNCONFIRMED -> 1
    }
}

private fun listenerCommand(
    installDir: Path,
    config: RelayServiceConfig,
    runtimePath: String,
): List<String> {
    val runtime = readJson(Paths.get(runtimePath))
    val python = runtime.optString("Python", "")
    if (python.isBlank()) throw IllegalArgumentException("Python runtime is unavailable.")
    val systemRoot = System.getenv("SystemRoot") ?: throw IllegalStateException("SystemRoot is unavailable.")
    val relay = installDir.resolve("public-sync").resolve("serve.py")
    val curl = Paths.get(systemRoot, "System32", "curl.exe")
    return listOf(
        python,
        "-B",
        "-u",
        relay.toString(),
        "--curl",
        curl.toString(),
        "--listen-port",
        config.localPort.toString(),
        "--windows-port",
        config.backendPort.toString(),
        "--token-file",
        config.tokenFile,
    )
}

private fun tunnelCommand(config: RelayServiceConfig): List<String> {
    val systemRoot = System.getenv("SystemRoot") ?: throw IllegalStateException("SystemRoot is unavailable.")
    val ssh = Paths.get(systemRoot, "System32", "OpenSSH", "ssh.exe")
    val interfaceAlias = NetworkInterface.getByName(config.interfaceAlias)
        ?: throw IllegalStateException("Relay network interface is unavailable: ${config.interfaceAlias}")
    val source = interfaceAlias.inetAddresses.toList()
        .filterIsInstance<Inet4Address>()
        .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        ?.hostAddress
        ?: throw IllegalStateException("Relay network interface has no IPv4 source address: ${config.interfaceAlias}")
    val loopback = InetAddress.getLoopbackAddress().hostAddress
    val forward = "$loopback:$REMOTE_FORWARD_PORT:$loopback:${config.localPort}"
    return listOf(
        ssh.toString(),
        "-F",
        "NUL",
        "-N",
        "-T",
        "-b",
        source,
        "-p",
        config.port.toString(),
        "-i",
        config.identityFile,
        "-R",
        forward,
        "-o",
        "BatchMode=yes",
        "-o",
        "IdentitiesOnly=yes",
        "-o",
        "StrictHostKeyChecking=yes",
        "-o",
        "UserKnownHostsFile=${config.knownHostsFile}",
        "-o",
        "ExitOnForwardFailure=yes",
        "-o",
        "ConnectTimeout=8",
        "-o",
        "ServerAliveInterval=15",
        "-o",
        "ServerAliveCountMax=3",
        "reduction-sync@${config.host}",
    )
}

private fun readJson(file: Path): JSONObject =
    JSONObject(Files.readString(file, StandardCharsets.UTF_8))
