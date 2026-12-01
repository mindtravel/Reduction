package com.mindtravel.reduction.desktop

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import com.mindtravel.reduction.core.VoiceTrace

/**
 * Reduction on a computer. The conversation — history, prompt, tools, cards, staff,
 * speech — is the very code the phone runs; this file is only its host: a small web
 * server on this machine alone, and a browser page as the screen, the speaker and the
 * microphone.
 *
 *   page ──POST /bridge/<method>──▶ the calls the phone's page makes to its app
 *   page ◀──GET /events (stream)── the events the app sends its page, and speech as PCM
 */
internal fun prepareDesktopSockets() {
    // The Windows JDK uses a Unix-domain socket when it creates an HTTP selector.
    if (DesktopRuntime.windows &&
        System.getProperty("jdk.net.unixdomain.tmpdir") == null) {
        val profile = System.getenv("USERPROFILE") ?: System.getProperty("user.home")
        val socketDir = java.nio.file.Files.createDirectories(File(profile, ".rd-sock").toPath())
        System.setProperty("jdk.net.unixdomain.tmpdir", socketDir.toString())
    }
}

/** The same shutdown boundary is exercised by the isolated workspace process test. */
internal fun installDesktopShutdown(stopServing: () -> Unit, closeWorkspaces: () -> Unit): Thread =
    Thread({ try { stopServing() } finally { closeWorkspaces() } }, "reduction-workspaces-stop").also {
        Runtime.getRuntime().addShutdownHook(it)
    }

fun main(args: Array<String>) {
    prepareDesktopSockets()
    WindowsPackage.checkStartup()
    val port = args.firstOrNull()?.toIntOrNull() ?: 8780
    val data = DesktopRuntime.dataDir
    val locations = listOf(data, DesktopRuntime.configDir, DesktopRuntime.root.canonicalFile).map(File::toPath)
    require(locations.indices.all { i -> locations.indices.all { j -> i == j || !locations[i].startsWith(locations[j]) } }) {
        "程序资源、配置和用户数据需要使用独立目录"
    }
    check(data.isDirectory || data.mkdirs()) { "无法打开个人数据目录：$data" }
    VoiceTrace.directory = data

    val server = try {
        HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    } catch (e: java.net.BindException) {
        System.err.println("端口 $port 已被占用。换一个端口启动，比如：./dev/maintenance/start-wsl.sh ${port + 1}")
        return
    }
    val desktop = DesktopStartupTiming.measure("construct") { Desktop(data, DesktopRuntime.configDir, port) }
    val requests = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    server.executor = requests
    installDesktopShutdown({ server.stop(0); requests.shutdown() }, desktop::closeWorkspaces)
    server.createContext("/") { exchange ->
        runCatching { desktop.handle(exchange) }.onFailure {
            // Said in the log: a request that fails without a word leaves nothing to go on.
            System.err.println("${exchange.requestMethod} ${exchange.requestURI} failed: $it")
            exchange.close()
        }
    }
    server.start()
    desktop.serverReady()
    println("Reduction 已启动：http://localhost:$port")
    println(if (desktop.usesSystemAudio) "声音和麦克风：这台电脑自己的设备" else "声音和麦克风：没找到系统音频工具，由打开页面的浏览器代劳（运行 platform/windows/install.sh 可装上）")
    println("数据在 ${data.path}，设置在 ${desktop.configDir.path}")
    Thread.currentThread().join()
}
